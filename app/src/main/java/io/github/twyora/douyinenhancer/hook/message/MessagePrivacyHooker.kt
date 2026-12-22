package io.github.twyora.douyinenhancer.hook.message

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.intercept
import com.highcapable.yukihookapi.hook.log.YLog
import io.github.twyora.douyinenhancer.config.ConfigManager
import io.github.twyora.douyinenhancer.hook.DouyinBaseHooker
import io.github.twyora.douyinenhancer.hook.HookOnMainProcess
import io.github.twyora.douyinenhancer.utils.Reflect.toClass
import io.github.twyora.douyinenhancer.utils.Reflect.toClassOrNull
import java.io.IOException
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * 抖音 41.5.0+ 全链路消息防撤回、阅后即焚防护与隐私增强 Hook：
 *
 * 1. 全链路消息防撤回（覆盖文本、表情、图片、语音、视频及只能看一次的照片）：
 *    - 内容缓存：实时缓存每条有效消息的原始 content、msgType（按 uuid 索引），防止撤回指令用空串/{}覆盖或重建空消息。
 *    - 写入拦截：Hook Message.putExt(Map)、addExt(String, String)、setExt(ConcurrentHashMap)、
 *      setExtStr(String) 及所有 (ConcurrentHashMap) -> Unit 方法（覆盖 41.5.0 的 LJJLIIIJJI），
 *      在落库前剥离撤回与阅后即焚销毁标记。
 *    - 内容与状态保护：Hook Message.setContent(String)、所有 (Int, Object) / (Object) 内容写方法
 *      （覆盖 41.5.0 的 LJJJJJL / LJJJJZ）、setMsgType(Int)、setDeleted(Int)、setSvrStatus(Int)，
 *      阻止将已收到消息清空或标记为已删除。
 *    - 读取兜底：Hook Message.isRecalled()、getExt()、getExtValue(String)、getContent()，
 *      若发现被拦截消息的 content 为空则自动从缓存恢复原始内容，并按开关为文本消息追加 " [已撤回]"。
 *    - 回调拦截：Hook GlobalMsgObserver.onRecallMessage(Message) 阻断撤回通知副作用并按开关弹出轻提示。
 *
 * 2. 禁用已读回执：
 *    - Hook ConversationListModel.markConversationRead(String) / (String, Long)
 *
 * 3. 禁用输入状态上报：
 *    - 动态 Hook IABDepend 实现类的 enableSendInputStatus()
 */
@HookOnMainProcess
object MessagePrivacyHooker : DouyinBaseHooker() {
    private val TAG = this::class.simpleName

    private const val MESSAGE_CLASS = "com.bytedance.im.core.model.Message"
    private const val GLOBAL_MSG_OBSERVER_CLASS = "com.ss.android.ugc.aweme.im.sdk.chat.GlobalMsgObserver"
    private const val CONVERSATION_LIST_MODEL_CLASS = "com.bytedance.im.core.model.ConversationListModel"
    private const val IM_SDK_CONTEXT_CLASS = "com.bytedance.im.core.mi.IMSdkContext"
    private const val SS_HTTP_CALL_CLASS = "com.bytedance.retrofit2.SsHttpCall"

    private val ONCE_VIEW_CONTENT_CLASSES = listOf(
        "com.ss.android.ugc.aweme.im.sdk.chat.model.StoryPictureContent",
        "com.ss.android.ugc.aweme.im.sdk.chat.model.StoryVideoContent",
        "com.ss.android.ugc.aweme.im.sdk.chat.model.TextContent"
    )

    private val BLOCKED_READ_ONCE_PATHS = listOf(
        "/im/read_once/has_read",
        "/im/read_once/mark"
    )

    private const val EXT_PREVENT_MARK = "dy_anti_recall"
    private const val RECALL_HIDED_KEYWORD = "Recall Content Hided"
    private const val RECALLED_SUFFIX = " [已撤回]"
    private const val MAX_CACHE_SIZE = 1000

    private val RECALL_EXT_KEYS = setOf(
        "s:is_recalled",
        "s:recalled",
        "s:recalled_hint",
        "s:recall_role",
        "s:text_recall_timestamp"
    )

    private val ONCE_VIEW_DESTROY_EXT_KEYS = setOf(
        "a:s_rip_media",
        "a:s_async_hide_msg",
        "a:s_async_hide_status"
    )

    private val BLOCKED_EXT_KEYS = RECALL_EXT_KEYS + ONCE_VIEW_DESTROY_EXT_KEYS

    private val mainHandler = Handler(Looper.getMainLooper())
    private val toastedUuids = Collections.synchronizedSet(HashSet<String>())
    private val preventedUuids = Collections.synchronizedSet(HashSet<String>())
    private val savedContents = ConcurrentHashMap<String, String>()
    private val savedMsgTypes = ConcurrentHashMap<String, Int>()
    private val hookedInputStatusClasses = Collections.synchronizedSet(HashSet<String>())

    @Volatile
    private var targetApplication: Application? = null

    fun init(application: Application) {
        targetApplication = application
    }

    private val targetClassLoader: ClassLoader?
        get() = targetApplication?.classLoader

    override fun onHook() {
        installMessageAntiRecallHooks().onFailure {
            YLog.error("$TAG: failed to install message anti-recall hooks", it)
        }
        installUnlockOnceViewMediaHooks().onFailure {
            YLog.error("$TAG: failed to install unlock once-view media hooks", it)
        }
        installDisableReadReceiptHook().onFailure {
            YLog.error("$TAG: failed to install disable read receipt hook", it)
        }
        installDisableTypingStatusHook().onFailure {
            YLog.error("$TAG: failed to install disable typing status hook", it)
        }
    }

    private fun installMessageAntiRecallHooks(): Result<Unit> = runCatching {
        val loader = targetClassLoader ?: return@runCatching
        val messageClass = MESSAGE_CLASS.toClass(loader)
        val extField = findFieldOrNull(messageClass, "ext")
        val localExtField = findFieldOrNull(messageClass, "localExt")
        val contentField = findFieldOrNull(messageClass, "content")
        val msgTypeField = findFieldOrNull(messageClass, "msgType")
        val uuidField = findFieldOrNull(messageClass, "uuid")
        val isSelfMethod = findMethodOrNull(messageClass, "isSelf")

        // 1. 拦截 putExt(Map)
        messageClass.resolve().firstMethodOrNull {
            name = "putExt"
            parameters(Map::class)
        }?.intercept {
            snapshotValidMessage(instance, uuidField, contentField, msgTypeField)
            if (shouldInterceptMessage(instance, uuidField, contentField, isSelfMethod)) {
                val incoming = args.firstOrNull() as? Map<*, *>
                if (incoming != null && containsBlockedKey(incoming)) {
                    val sanitized = LinkedHashMap<String, String>()
                    var wasRecall = false
                    for ((k, v) in incoming) {
                        val key = k as? String ?: continue
                        val value = v as? String ?: continue
                        if (key in BLOCKED_EXT_KEYS) {
                            if (key in RECALL_EXT_KEYS) wasRecall = true
                        } else {
                            sanitized[key] = value
                        }
                    }
                    sanitized[EXT_PREVENT_MARK] = "true"
                    val uuid = readStringField(instance, uuidField)
                    markPreventedEverywhere(instance, uuid, extField, localExtField)
                    if (wasRecall) {
                        onRecallIntercepted(uuid)
                    }
                    return@intercept proceed(arrayOf(sanitized))
                }
            }
            proceed()
        }

        // 2. 拦截 addExt(String, String)
        messageClass.resolve().firstMethodOrNull {
            name = "addExt"
            parameters(String::class, String::class)
        }?.intercept {
            snapshotValidMessage(instance, uuidField, contentField, msgTypeField)
            val key = args.firstOrNull() as? String
            if (key != null && key in BLOCKED_EXT_KEYS && shouldInterceptMessage(instance, uuidField, contentField, isSelfMethod)) {
                val uuid = readStringField(instance, uuidField)
                markPreventedEverywhere(instance, uuid, extField, localExtField)
                if (key in RECALL_EXT_KEYS) {
                    onRecallIntercepted(uuid)
                }
                return@intercept null
            }
            proceed()
        }

        // 3. 拦截 setExt(ConcurrentHashMap) 及 41.5.0 的 LJJLIIIJJI(ConcurrentHashMap)
        messageClass.declaredMethods
            .filter { m ->
                m.returnType == Void.TYPE &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == ConcurrentHashMap::class.java
            }
            .forEach { setterMethod ->
                messageClass.resolve().firstMethodOrNull {
                    name = setterMethod.name
                    parameters(ConcurrentHashMap::class)
                }?.intercept {
                    snapshotValidMessage(instance, uuidField, contentField, msgTypeField)
                    if (shouldInterceptMessage(instance, uuidField, contentField, isSelfMethod)) {
                        @Suppress("UNCHECKED_CAST")
                        val map = args.firstOrNull() as? ConcurrentHashMap<String, String>
                        if (map != null) {
                            val wasRecall = stripBlockedKeys(map)
                            if (wasRecall != null) {
                                map[EXT_PREVENT_MARK] = "true"
                                val uuid = readStringField(instance, uuidField)
                                markPreventedEverywhere(instance, uuid, extField, localExtField)
                                if (wasRecall) {
                                    onRecallIntercepted(uuid)
                                }
                            }
                        }
                    }
                    proceed()
                }
            }

        // 4. 拦截 setExtStr(String)
        messageClass.resolve().firstMethodOrNull {
            name = "setExtStr"
            parameters(String::class)
        }?.intercept {
            snapshotValidMessage(instance, uuidField, contentField, msgTypeField)
            val rawStr = args.firstOrNull() as? String
            if (rawStr != null && ConfigManager.message.antiRecallEnabled.value && containsBlockedKeyInRaw(rawStr)) {
                val uuid = readStringField(instance, uuidField)
                val content = readStringField(instance, contentField)
                val hasValid = isValidContent(content) || (uuid != null && savedContents.containsKey(uuid))
                if (hasValid || content == null) {
                    val cleaned = stripBlockedKeysFromJson(rawStr)
                    if (cleaned != null) {
                        markPreventedEverywhere(instance, uuid, extField, localExtField)
                        return@intercept proceed(arrayOf(cleaned))
                    }
                }
            }
            proceed()
        }

        // 5. 内容写入保护：Message.setContent(String)
        messageClass.resolve().firstMethodOrNull {
            name = "setContent"
            parameters(String::class)
        }?.intercept {
            val newContent = args.firstOrNull() as? String
            val uuid = readStringField(instance, uuidField)
            val oldContent = readStringField(instance, contentField)

            if (isValidContent(newContent) && uuid != null) {
                cacheContent(uuid, newContent!!)
            }

            if (ConfigManager.message.antiRecallEnabled.value && !isValidContent(newContent)) {
                val cached = if (uuid != null) savedContents[uuid] else null
                if (isValidContent(oldContent)) {
                    YLog.debug("$TAG: blocked clearing content on uuid=$uuid (new=$newContent)")
                    return@intercept null
                }
                if (isValidContent(cached)) {
                    YLog.debug("$TAG: restored cached content in setContent for uuid=$uuid")
                    return@intercept proceed(arrayOf(cached))
                }
            }
            proceed()
        }

        // 6. 保护混淆的内容写方法：LJJJJJL(Int, Object) / LJJJJZ(Object) 等
        messageClass.declaredMethods
            .filter { m ->
                m.returnType == Void.TYPE &&
                    (
                        (m.parameterTypes.size == 2 && m.parameterTypes[0] == Int::class.javaPrimitiveType && m.parameterTypes[1] == Any::class.java) ||
                            (m.parameterTypes.size == 1 && m.parameterTypes[0] == Any::class.java && m.name != "equals")
                        )
            }
            .forEach { method ->
                val params = method.parameterTypes
                val resolver = if (params.size == 2) {
                    messageClass.resolve().firstMethodOrNull {
                        name = method.name
                        parameters(Int::class, Any::class)
                    }
                } else {
                    messageClass.resolve().firstMethodOrNull {
                        name = method.name
                        parameters(Any::class)
                    }
                }
                resolver?.intercept {
                    if (ConfigManager.message.antiRecallEnabled.value) {
                        val objArg = if (params.size == 2) args.getOrNull(1) else args.firstOrNull()
                        val isClearing = objArg == null || (objArg is String && !isValidContent(objArg))
                        if (isClearing) {
                            val uuid = readStringField(instance, uuidField)
                            val oldContent = readStringField(instance, contentField)
                            if (isPrevented(instance, uuid, extField, localExtField) &&
                                (isValidContent(oldContent) || (uuid != null && savedContents.containsKey(uuid)))
                            ) {
                                YLog.debug("$TAG: blocked clearing contentObj via ${method.name} for uuid=$uuid")
                                return@intercept null
                            }
                        }
                    }
                    proceed()
                }
            }

        // 7. 保护 msgType / deleted / svrStatus 不被撤回指令篡改
        messageClass.resolve().firstMethodOrNull {
            name = "setMsgType"
            parameters(Int::class)
        }?.intercept {
            val newType = args.firstOrNull() as? Int
            val uuid = readStringField(instance, uuidField)
            if (newType != null && newType > 0 && uuid != null && !isPrevented(instance, uuid, extField, localExtField)) {
                savedMsgTypes[uuid] = newType
            }
            if (ConfigManager.message.antiRecallEnabled.value && uuid != null && isPrevented(instance, uuid, extField, localExtField)) {
                val savedType = savedMsgTypes[uuid]
                if (savedType != null && newType != savedType) {
                    YLog.debug("$TAG: blocked changing msgType from $savedType to $newType for uuid=$uuid")
                    return@intercept proceed(arrayOf(savedType))
                }
            }
            proceed()
        }

        listOf("setDeleted", "setSvrStatus").forEach { statusMethod ->
            messageClass.resolve().firstMethodOrNull {
                name = statusMethod
                parameters(Int::class)
            }?.intercept {
                val newVal = args.firstOrNull() as? Int
                val uuid = readStringField(instance, uuidField)
                if (ConfigManager.message.antiRecallEnabled.value && newVal == 1 && isPrevented(instance, uuid, extField, localExtField)) {
                    YLog.debug("$TAG: blocked $statusMethod(1) for prevented uuid=$uuid")
                    return@intercept null
                }
                proceed()
            }
        }

        // 8. 读取兜底：Message.isRecalled()
        messageClass.resolve().firstMethod {
            name = "isRecalled"
            emptyParameters()
        }.intercept {
            val original = proceed() as? Boolean ?: false
            snapshotValidMessage(instance, uuidField, contentField, msgTypeField)
            if (!shouldInterceptMessage(instance, uuidField, contentField, isSelfMethod)) {
                return@intercept original
            }
            val ext = readExtField(instance, extField)
            val stripped = if (ext != null) stripBlockedKeys(ext) else null
            if (!original && stripped == null) {
                return@intercept false
            }
            val uuid = readStringField(instance, uuidField)
            markPreventedEverywhere(instance, uuid, extField, localExtField)
            false
        }

        // 9. 读取兜底：Message.getExt()
        messageClass.resolve().firstMethodOrNull {
            name = "getExt"
            emptyParameters()
        }?.intercept {
            @Suppress("UNCHECKED_CAST")
            val ext = proceed() as? MutableMap<String, String> ?: return@intercept null
            snapshotValidMessage(instance, uuidField, contentField, msgTypeField)
            if (shouldInterceptMessage(instance, uuidField, contentField, isSelfMethod)) {
                val stripped = stripBlockedKeys(ext)
                if (stripped != null) {
                    val uuid = readStringField(instance, uuidField)
                    ext[EXT_PREVENT_MARK] = "true"
                    markPreventedEverywhere(instance, uuid, extField, localExtField)
                }
            }
            ext
        }

        // 10. 读取兜底：Message.getExtValue(String)
        messageClass.resolve().firstMethodOrNull {
            name = "getExtValue"
            parameters(String::class)
        }?.intercept {
            val key = args.firstOrNull() as? String
            if (key != null && key in BLOCKED_EXT_KEYS && shouldInterceptMessage(instance, uuidField, contentField, isSelfMethod)) {
                return@intercept null
            }
            proceed()
        }

        // 11. 读取恢复与文本标记：Message.getContent()
        messageClass.resolve().firstMethodOrNull {
            name = "getContent"
            emptyParameters()
        }?.intercept {
            var content = proceed() as? String
            val uuid = readStringField(instance, uuidField)

            if (isValidContent(content) && uuid != null) {
                cacheContent(uuid, content!!)
                readIntField(instance, msgTypeField)?.takeIf { it > 0 }?.let { savedMsgTypes[uuid] = it }
            } else if (ConfigManager.message.antiRecallEnabled.value && uuid != null) {
                val cached = savedContents[uuid]
                if (isValidContent(cached)) {
                    content = cached
                    runCatching { contentField?.set(instance, cached) }
                }
            }

            if (content == null || !ConfigManager.message.antiRecallEnabled.value || !ConfigManager.message.antiRecallAppendTag.value) {
                return@intercept content
            }
            if (!isValidContent(content)) {
                return@intercept content
            }
            if (!isPrevented(instance, uuid, extField, localExtField)) {
                return@intercept content
            }
            appendRecalledSuffixToJsonText(content)
        }

        // 12. 回调拦截：GlobalMsgObserver.onRecallMessage(Message)
        GLOBAL_MSG_OBSERVER_CLASS.toClassOrNull(loader)?.resolve()?.firstMethodOrNull {
            name = "onRecallMessage"
            parameters(messageClass)
        }?.intercept {
            val message = args.firstOrNull() ?: return@intercept proceed()
            snapshotValidMessage(message, uuidField, contentField, msgTypeField)
            if (!shouldInterceptMessage(message, uuidField, contentField, isSelfMethod)) {
                return@intercept proceed()
            }
            val uuid = readStringField(message, uuidField)
            val ext = readExtField(message, extField)
            if (ext != null) {
                stripBlockedKeys(ext)
                ext[EXT_PREVENT_MARK] = "true"
            }
            markPreventedEverywhere(message, uuid, extField, localExtField)
            onRecallIntercepted(uuid)
            null
        }

        YLog.info("$TAG: full-pipeline message anti-recall & content-preservation hooks installed")
    }

    private fun installUnlockOnceViewMediaHooks(): Result<Unit> = runCatching {
        val loader = targetClassLoader ?: return@runCatching

        // 1. 解除 StoryPictureContent / StoryVideoContent / TextContent 的 isOnceView 标记
        //    使其作为普通私信图片/视频打开：支持多次查看、原生保存到相册、不触发一次性销毁流程
        ONCE_VIEW_CONTENT_CLASSES.forEach { contentClsName ->
            val contentCls = contentClsName.toClassOrNull(loader) ?: return@forEach
            val isOnceViewField = findFieldOrNull(contentCls, "isOnceView") ?: return@forEach
            val adapterCls = "$contentClsName\$GsonTypeAdapter".toClassOrNull(loader) ?: return@forEach

            adapterCls.declaredMethods
                .filter { it.name == "read" && it.parameterTypes.size == 1 }
                .forEach { readMethod ->
                    adapterCls.resolve().firstMethodOrNull {
                        name = readMethod.name
                        parameters(readMethod.parameterTypes[0])
                    }?.intercept {
                        val obj = proceed()
                        if (obj != null && ConfigManager.message.unlockOnceViewMedia.value && contentCls.isInstance(obj)) {
                            runCatching {
                                if (isOnceViewField.getBoolean(obj)) {
                                    isOnceViewField.setBoolean(obj, false)
                                    YLog.debug("$TAG: cleared isOnceView on ${contentCls.simpleName}")
                                }
                            }
                        }
                        obj
                    }
                }
        }

        // 2. 拦截 /im/read_once/has_read 与 /im/read_once/mark 上报，防止服务端标记已读并撤回
        SS_HTTP_CALL_CLASS.toClassOrNull(loader)?.let { callCls ->
            val requestMethod = findMethodOrNull(callCls, "request")
            callCls.resolve().firstMethodOrNull {
                name = "enqueue"
            }?.intercept {
                if (ConfigManager.message.unlockOnceViewMedia.value && isBlockedReadOnceCall(instance, requestMethod)) {
                    YLog.info("$TAG: blocked read_once enqueue report")
                    return@intercept null
                }
                proceed()
            }
            callCls.resolve().firstMethodOrNull {
                name = "execute"
                emptyParameters()
            }?.intercept {
                if (ConfigManager.message.unlockOnceViewMedia.value && isBlockedReadOnceCall(instance, requestMethod)) {
                    YLog.info("$TAG: blocked read_once execute report")
                    throw IOException("Blocked read_once destroy report")
                }
                proceed()
            }
        }

        // 3. 清除 FLAG_SECURE，允许浏览仅看一次照片/视频时自由截屏与录屏
        Window::class.java.resolve().firstMethodOrNull {
            name = "setFlags"
            parameters(Int::class, Int::class)
        }?.intercept {
            if (ConfigManager.message.unlockOnceViewMedia.value) {
                val flags = args.getOrNull(0) as? Int
                val mask = args.getOrNull(1) as? Int
                if (flags != null && mask != null && (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                    val newFlags = flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                    return@intercept proceed(arrayOf(newFlags, mask))
                }
            }
            proceed()
        }

        Window::class.java.resolve().firstMethodOrNull {
            name = "addFlags"
            parameters(Int::class)
        }?.intercept {
            if (ConfigManager.message.unlockOnceViewMedia.value) {
                val flags = args.firstOrNull() as? Int
                if (flags != null && (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                    val newFlags = flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                    return@intercept proceed(arrayOf(newFlags))
                }
            }
            proceed()
        }

        YLog.info("$TAG: unlock once-view media hooks installed")
    }

    private fun isBlockedReadOnceCall(callObj: Any, requestMethod: Method?): Boolean = runCatching {
        val request = requestMethod?.invoke(callObj) ?: return@runCatching false
        val getUrlMethod = findMethodOrNull(request.javaClass, "getUrl") ?: return@runCatching false
        val url = getUrlMethod.invoke(request) as? String ?: return@runCatching false
        BLOCKED_READ_ONCE_PATHS.any { url.contains(it) }
    }.getOrDefault(false)

    private fun installDisableReadReceiptHook(): Result<Unit> = runCatching {
        val loader = targetClassLoader ?: return@runCatching
        val modelClass = CONVERSATION_LIST_MODEL_CLASS.toClassOrNull(loader) ?: return@runCatching
        modelClass.resolve().firstMethodOrNull {
            name = "markConversationRead"
            parameters(String::class)
        }?.intercept {
            if (ConfigManager.message.disableReadReceipt.value) {
                YLog.debug("$TAG: blocked markConversationRead(String)")
                return@intercept null
            }
            proceed()
        }
        modelClass.resolve().firstMethodOrNull {
            name = "markConversationRead"
            parameters(String::class, Long::class)
        }?.intercept {
            if (ConfigManager.message.disableReadReceipt.value) {
                YLog.debug("$TAG: blocked markConversationRead(String, Long)")
                return@intercept null
            }
            proceed()
        }
        YLog.info("$TAG: disable read receipt hook installed")
    }

    private fun installDisableTypingStatusHook(): Result<Unit> = runCatching {
        val loader = targetClassLoader ?: return@runCatching
        val sdkContextClass = IM_SDK_CONTEXT_CLASS.toClassOrNull(loader) ?: return@runCatching
        sdkContextClass.resolve().firstMethodOrNull {
            name = "getAB"
            emptyParameters()
        }?.intercept {
            val abDepend = proceed() ?: return@intercept null
            val implClass = abDepend.javaClass
            if (hookedInputStatusClasses.add(implClass.name)) {
                runCatching {
                    implClass.resolve().firstMethodOrNull {
                        name = "enableSendInputStatus"
                        emptyParameters()
                    }?.intercept {
                        if (ConfigManager.message.disableTypingStatus.value) {
                            return@intercept false
                        }
                        proceed()
                    }
                    YLog.info("$TAG: hooked enableSendInputStatus on ${implClass.name}")
                }
            }
            abDepend
        }
    }

    private fun snapshotValidMessage(
        message: Any,
        uuidField: Field?,
        contentField: Field?,
        msgTypeField: Field?
    ) {
        val uuid = readStringField(message, uuidField) ?: return
        val content = readStringField(message, contentField)
        if (isValidContent(content)) {
            cacheContent(uuid, content!!)
        }
        val msgType = readIntField(message, msgTypeField)
        if (msgType != null && msgType > 0 && !savedMsgTypes.containsKey(uuid)) {
            savedMsgTypes[uuid] = msgType
        }
    }

    private fun cacheContent(uuid: String, content: String) {
        if (savedContents.size > MAX_CACHE_SIZE) {
            savedContents.clear()
            savedMsgTypes.clear()
        }
        savedContents[uuid] = content
    }

    private fun isValidContent(content: String?): Boolean {
        if (content.isNullOrBlank()) return false
        val trimmed = content.trim()
        if (trimmed == "{}" || trimmed == "null") return false
        if (trimmed.contains(RECALL_HIDED_KEYWORD)) return false
        return true
    }

    private fun shouldInterceptMessage(
        message: Any,
        uuidField: Field?,
        contentField: Field?,
        isSelfMethod: Method?
    ): Boolean {
        if (!ConfigManager.message.antiRecallEnabled.value) {
            return false
        }
        val uuid = readStringField(message, uuidField)
        val content = readStringField(message, contentField)
        if (content != null && content.contains(RECALL_HIDED_KEYWORD) && (uuid == null || !savedContents.containsKey(uuid))) {
            return false
        }
        if (!ConfigManager.message.antiRecallIncludeSelf.value && isSelfMessage(message, isSelfMethod)) {
            return false
        }
        return true
    }

    private fun containsBlockedKey(map: Map<*, *>): Boolean = BLOCKED_EXT_KEYS.any { map.containsKey(it) }

    private fun containsBlockedKeyInRaw(raw: String): Boolean = BLOCKED_EXT_KEYS.any { raw.contains(it) }

    private fun stripBlockedKeys(map: MutableMap<String, String>): Boolean? {
        var matched = false
        var wasRecall = false
        for (key in BLOCKED_EXT_KEYS) {
            if (map.containsKey(key)) {
                map.remove(key)
                matched = true
                if (key in RECALL_EXT_KEYS) {
                    wasRecall = true
                }
            }
        }
        return if (matched) wasRecall else null
    }

    private fun stripBlockedKeysFromJson(raw: String): String? {
        if (!raw.startsWith("{")) return null
        return runCatching {
            val json = JSONObject(raw)
            var changed = false
            for (key in BLOCKED_EXT_KEYS) {
                if (json.has(key)) {
                    json.remove(key)
                    changed = true
                }
            }
            if (!changed) return null
            json.put(EXT_PREVENT_MARK, "true")
            json.toString()
        }.getOrNull()
    }

    private fun markPreventedEverywhere(
        message: Any,
        uuid: String?,
        extField: Field?,
        localExtField: Field?
    ) {
        if (uuid != null) {
            if (preventedUuids.size > MAX_CACHE_SIZE) {
                preventedUuids.clear()
            }
            preventedUuids.add(uuid)
        }
        runCatching { readExtField(message, extField)?.put(EXT_PREVENT_MARK, "true") }
        runCatching { readExtField(message, localExtField)?.put(EXT_PREVENT_MARK, "true") }
    }

    private fun isPrevented(
        message: Any,
        uuid: String?,
        extField: Field?,
        localExtField: Field?
    ): Boolean {
        if (uuid != null && preventedUuids.contains(uuid)) return true
        if (readExtField(message, extField)?.get(EXT_PREVENT_MARK) == "true") return true
        return readExtField(message, localExtField)?.get(EXT_PREVENT_MARK) == "true"
    }

    private fun onRecallIntercepted(uuid: String?) {
        YLog.info("$TAG: intercepted recall message, uuid=$uuid, hasCachedContent=${uuid != null && savedContents.containsKey(uuid)}")
        if (ConfigManager.message.antiRecallShowToast.value) {
            showRecallToastOnce(uuid)
        }
    }

    private fun appendRecalledSuffixToJsonText(content: String): String {
        if (!content.startsWith("{") || !content.contains("\"text\"")) {
            return content
        }
        return runCatching {
            val json = JSONObject(content)
            if (!json.has("text")) return content
            val text = json.optString("text", "")
            if (text.isEmpty() || text.endsWith(RECALLED_SUFFIX)) {
                return content
            }
            json.put("text", text + RECALLED_SUFFIX)
            json.toString()
        }.getOrDefault(content)
    }

    @Suppress("UNCHECKED_CAST")
    private fun readExtField(message: Any, field: Field?): MutableMap<String, String>? = runCatching {
        field?.get(message) as? MutableMap<String, String>
    }.getOrNull()

    private fun readStringField(message: Any, field: Field?): String? = runCatching {
        field?.get(message) as? String
    }.getOrNull()

    private fun readIntField(message: Any, field: Field?): Int? = runCatching {
        field?.get(message) as? Int
    }.getOrNull()

    private fun isSelfMessage(message: Any, isSelfMethod: Method?): Boolean = runCatching {
        isSelfMethod?.invoke(message) as? Boolean ?: false
    }.getOrDefault(false)

    private fun showRecallToastOnce(uuid: String?) {
        if (uuid != null && !toastedUuids.add(uuid)) {
            return
        }
        if (toastedUuids.size > 200) {
            toastedUuids.clear()
        }
        val ctx = targetApplication ?: return
        mainHandler.post {
            runCatching {
                Toast.makeText(ctx, "已拦截一条撤回消息", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun findFieldOrNull(cls: Class<*>, name: String): Field? = runCatching {
        cls.getDeclaredField(name).apply { isAccessible = true }
    }.getOrNull()

    private fun findMethodOrNull(cls: Class<*>, name: String, vararg paramTypes: Class<*>): Method? =
        runCatching {
            cls.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
        }.recoverCatching {
            cls.getMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrNull()
}
