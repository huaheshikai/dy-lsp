package io.github.twyora.douyinenhancer.hook.message

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.intercept
import com.highcapable.yukihookapi.hook.log.YLog
import io.github.twyora.douyinenhancer.config.ConfigManager
import io.github.twyora.douyinenhancer.hook.DouyinBaseHooker
import io.github.twyora.douyinenhancer.hook.HookOnMainProcess
import io.github.twyora.douyinenhancer.utils.Reflect.toClass
import io.github.twyora.douyinenhancer.utils.Reflect.toClassOrNull
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * 抖音 41.5.0+ 全链路消息防撤回、阅后即焚防护与隐私增强 Hook：
 *
 * 1. 全链路消息防撤回（覆盖文本、表情、图片、语音、视频及只能看一次的照片）：
 *    - 写入拦截：Hook Message.putExt(Map)、addExt(String, String)、setExt(ConcurrentHashMap)、
 *      setExtStr(String) 以及所有 (ConcurrentHashMap) -> Unit 方法（自动命中 41.5.0 的 LJJLIIIJJI），
 *      在 RecallMsgCmdProcessor / UpdateMessageExtCmdProcessor 落库前剥离撤回与阅后即焚销毁标记：
 *      s:is_recalled、s:recalled、s:recalled_hint、s:recall_role、s:text_recall_timestamp、
 *      a:s_rip_media、a:s_async_hide_msg、a:s_async_hide_status。
 *    - 读取兜底：Hook Message.isRecalled()、getExt()、getExtValue(String)，防止 UI 直接读 ext 绕过。
 *    - 内容保护：Hook Message.setContent(String) 阻止 Recall Content Hided 覆写本地已收到的原内容；
 *      Hook Message.getContent() 按开关为被拦截的文本消息追加 " [已撤回]"。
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

    private const val EXT_PREVENT_MARK = "dy_anti_recall"
    private const val RECALL_HIDED_KEYWORD = "Recall Content Hided"
    private const val RECALLED_SUFFIX = " [已撤回]"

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
        val uuidField = findFieldOrNull(messageClass, "uuid")
        val isSelfMethod = findMethodOrNull(messageClass, "isSelf")

        // 1. 拦截所有写入 ext 的方法：putExt(Map)
        messageClass.resolve().firstMethodOrNull {
            name = "putExt"
            parameters(Map::class)
        }?.intercept {
            if (shouldInterceptMessage(instance, contentField, isSelfMethod)) {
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
                    markLocalExtPrevented(instance, localExtField)
                    if (wasRecall) {
                        onRecallIntercepted(readStringField(instance, uuidField))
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
            val key = args.firstOrNull() as? String
            if (key != null && key in BLOCKED_EXT_KEYS && shouldInterceptMessage(instance, contentField, isSelfMethod)) {
                markLocalExtPrevented(instance, localExtField)
                putExtFieldFlag(instance, extField)
                if (key in RECALL_EXT_KEYS) {
                    onRecallIntercepted(readStringField(instance, uuidField))
                }
                return@intercept null
            }
            proceed()
        }

        // 3. 拦截 setExt(ConcurrentHashMap) 及 41.5.0 混淆的 LJJLIIIJJI(ConcurrentHashMap) 等所有同签名 setter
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
                    if (shouldInterceptMessage(instance, contentField, isSelfMethod)) {
                        @Suppress("UNCHECKED_CAST")
                        val map = args.firstOrNull() as? ConcurrentHashMap<String, String>
                        if (map != null) {
                            val wasRecall = stripBlockedKeys(map)
                            if (wasRecall != null) {
                                map[EXT_PREVENT_MARK] = "true"
                                markLocalExtPrevented(instance, localExtField)
                                if (wasRecall) {
                                    onRecallIntercepted(readStringField(instance, uuidField))
                                }
                            }
                        }
                    }
                    proceed()
                }
            }

        // 4. 拦截 setExtStr(String)（DB 反序列化或 JSON 字符串直接写入场景）
        messageClass.resolve().firstMethodOrNull {
            name = "setExtStr"
            parameters(String::class)
        }?.intercept {
            val rawStr = args.firstOrNull() as? String
            if (rawStr != null && ConfigManager.message.antiRecallEnabled.value && containsBlockedKeyInRaw(rawStr)) {
                val content = readStringField(instance, contentField)
                if (content == null || !content.contains(RECALL_HIDED_KEYWORD)) {
                    val cleaned = stripBlockedKeysFromJson(rawStr)
                    if (cleaned != null) {
                        markLocalExtPrevented(instance, localExtField)
                        return@intercept proceed(arrayOf(cleaned))
                    }
                }
            }
            proceed()
        }

        // 5. 读取兜底：Message.isRecalled()
        messageClass.resolve().firstMethod {
            name = "isRecalled"
            emptyParameters()
        }.intercept {
            val original = proceed() as? Boolean ?: false
            if (!shouldInterceptMessage(instance, contentField, isSelfMethod)) {
                return@intercept original
            }
            val ext = readExtField(instance, extField)
            val stripped = if (ext != null) stripBlockedKeys(ext) else null
            if (!original && stripped == null) {
                return@intercept false
            }
            ext?.put(EXT_PREVENT_MARK, "true")
            markLocalExtPrevented(instance, localExtField)
            false
        }

        // 6. 读取兜底：Message.getExt()（防止 UI 直接读取 ext["s:is_recalled"] / ext["a:s_rip_media"]）
        messageClass.resolve().firstMethodOrNull {
            name = "getExt"
            emptyParameters()
        }?.intercept {
            @Suppress("UNCHECKED_CAST")
            val ext = proceed() as? MutableMap<String, String> ?: return@intercept null
            if (shouldInterceptMessage(instance, contentField, isSelfMethod)) {
                val stripped = stripBlockedKeys(ext)
                if (stripped != null) {
                    ext[EXT_PREVENT_MARK] = "true"
                    markLocalExtPrevented(instance, localExtField)
                }
            }
            ext
        }

        // 7. 读取兜底：Message.getExtValue(String)
        messageClass.resolve().firstMethodOrNull {
            name = "getExtValue"
            parameters(String::class)
        }?.intercept {
            val key = args.firstOrNull() as? String
            if (key != null && key in BLOCKED_EXT_KEYS && shouldInterceptMessage(instance, contentField, isSelfMethod)) {
                return@intercept null
            }
            proceed()
        }

        // 8. 内容保护：Message.setContent(String)
        messageClass.resolve().firstMethodOrNull {
            name = "setContent"
            parameters(String::class)
        }?.intercept {
            if (ConfigManager.message.antiRecallEnabled.value) {
                val newContent = args.firstOrNull() as? String
                if (newContent != null && newContent.contains(RECALL_HIDED_KEYWORD)) {
                    val oldContent = readStringField(instance, contentField)
                    if (!oldContent.isNullOrBlank() && !oldContent.contains(RECALL_HIDED_KEYWORD)) {
                        YLog.debug("$TAG: blocked overwriting valid message content with Recall Content Hided")
                        return@intercept null
                    }
                }
            }
            proceed()
        }

        // 9. 文本撤回标记：Message.getContent()
        messageClass.resolve().firstMethodOrNull {
            name = "getContent"
            emptyParameters()
        }?.intercept {
            val content = proceed() as? String ?: return@intercept null
            if (!ConfigManager.message.antiRecallEnabled.value || !ConfigManager.message.antiRecallAppendTag.value) {
                return@intercept content
            }
            if (content.isBlank() || content.contains(RECALL_HIDED_KEYWORD)) {
                return@intercept content
            }
            if (!isPrevented(instance, extField, localExtField)) {
                return@intercept content
            }
            appendRecalledSuffixToJsonText(content)
        }

        // 10. 回调拦截：GlobalMsgObserver.onRecallMessage(Message)
        GLOBAL_MSG_OBSERVER_CLASS.toClassOrNull(loader)?.resolve()?.firstMethodOrNull {
            name = "onRecallMessage"
            parameters(messageClass)
        }?.intercept {
            val message = args.firstOrNull() ?: return@intercept proceed()
            if (!shouldInterceptMessage(message, contentField, isSelfMethod)) {
                return@intercept proceed()
            }
            val ext = readExtField(message, extField)
            if (ext != null) {
                stripBlockedKeys(ext)
                ext[EXT_PREVENT_MARK] = "true"
            }
            markLocalExtPrevented(message, localExtField)
            onRecallIntercepted(readStringField(message, uuidField))
            null
        }

        YLog.info("$TAG: full-pipeline message anti-recall & once-view hooks installed")
    }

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

    private fun shouldInterceptMessage(
        message: Any,
        contentField: java.lang.reflect.Field?,
        isSelfMethod: Method?
    ): Boolean {
        if (!ConfigManager.message.antiRecallEnabled.value) {
            return false
        }
        val content = readStringField(message, contentField)
        if (content != null && content.contains(RECALL_HIDED_KEYWORD)) {
            return false
        }
        if (!ConfigManager.message.antiRecallIncludeSelf.value && isSelfMessage(message, isSelfMethod)) {
            return false
        }
        return true
    }

    private fun containsBlockedKey(map: Map<*, *>): Boolean = BLOCKED_EXT_KEYS.any { map.containsKey(it) }

    private fun containsBlockedKeyInRaw(raw: String): Boolean = BLOCKED_EXT_KEYS.any { raw.contains(it) }

    /**
     * 从可变 Map 中移除所有撤回/阅后即焚销毁 key。
     * @return null 表示未命中任何 key；true 表示命中了撤回 key；false 表示仅命中了阅后即焚销毁 key。
     */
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

    private fun onRecallIntercepted(uuid: String?) {
        YLog.info("$TAG: intercepted recall message, uuid=$uuid")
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
    private fun readExtField(message: Any, field: java.lang.reflect.Field?): MutableMap<String, String>? = runCatching {
        field?.get(message) as? MutableMap<String, String>
    }.getOrNull()

    private fun readStringField(message: Any, field: java.lang.reflect.Field?): String? = runCatching {
        field?.get(message) as? String
    }.getOrNull()

    private fun putExtFieldFlag(message: Any, extField: java.lang.reflect.Field?) {
        runCatching {
            readExtField(message, extField)?.put(EXT_PREVENT_MARK, "true")
        }
    }

    private fun markLocalExtPrevented(message: Any, localExtField: java.lang.reflect.Field?) {
        runCatching {
            readExtField(message, localExtField)?.put(EXT_PREVENT_MARK, "true")
        }
    }

    private fun isPrevented(
        message: Any,
        extField: java.lang.reflect.Field?,
        localExtField: java.lang.reflect.Field?
    ): Boolean {
        if (readExtField(message, extField)?.get(EXT_PREVENT_MARK) == "true") return true
        return readExtField(message, localExtField)?.get(EXT_PREVENT_MARK) == "true"
    }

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

    private fun findFieldOrNull(cls: Class<*>, name: String): java.lang.reflect.Field? = runCatching {
        cls.getDeclaredField(name).apply { isAccessible = true }
    }.getOrNull()

    private fun findMethodOrNull(cls: Class<*>, name: String, vararg paramTypes: Class<*>): Method? =
        runCatching {
            cls.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
        }.recoverCatching {
            cls.getMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrNull()
}
