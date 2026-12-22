package io.github.twyora.douyinenhancer.hook.message

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.view.View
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
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections

/**
 * 抖音 41.5.0+ 消息防撤回、仅看一次媒体解锁与隐私增强 Hook：
 *
 * 1. 源头拦截撤回与阅后即焚销毁指令（避免破坏本地 Message.content / contentObj 导致显示 null）：
 *    - RecallMsgCmdProcessor (41.5.0: X.1bEZ): 直接拦截 f(int, CommandMessage, MessageBody) 与
 *      M1(CommonPreSaveData, MessageBody, CommandMessage)，撤回指令在接触本地消息和 SQLite 前直接丢弃。
 *    - UpdateMessageExtCmdProcessor (41.5.0: X.1bEi): 检查 CommandMessage / MessageBody 是否包含
 *      s:is_recalled / s:recalled / a:s_rip_media / a:s_async_hide_msg / a:s_async_hide_status，
 *      命中则直接丢弃，普通 ext 更新（如表情回应）正常放行。
 * 2. 轻量兜底：
 *    - Message.isRecalled() / getExt() / getExtValue(String) / GlobalMsgObserver.onRecallMessage(Message)
 * 3. 仅看一次照片/视频解锁：
 *    - 清除 StoryPictureContent / StoryVideoContent / TextContent 的 isOnceView 标记
 *    - 拦截 /im/read_once/has_read 与 /im/read_once/mark 上报
 *    - 清除 Window FLAG_SECURE 允许截屏
 * 4. 禁用已读回执 & 禁用输入状态上报
 */
@HookOnMainProcess
object MessagePrivacyHooker : DouyinBaseHooker() {
    private val TAG = this::class.simpleName

    private const val MESSAGE_CLASS = "com.bytedance.im.core.model.Message"
    private const val COMMAND_MESSAGE_CLASS = "com.bytedance.im.core.model.CommandMessage"
    private const val MESSAGE_BODY_CLASS = "com.bytedance.im.core.proto.MessageBody"
    private const val COMMON_PRE_SAVE_DATA_CLASS = "com.bytedance.im.core.internal.data.save.bean.CommonPreSaveData"
    private const val GLOBAL_MSG_OBSERVER_CLASS = "com.ss.android.ugc.aweme.im.sdk.chat.GlobalMsgObserver"
    private const val CONVERSATION_LIST_MODEL_CLASS = "com.bytedance.im.core.model.ConversationListModel"
    private const val IM_SDK_CONTEXT_CLASS = "com.bytedance.im.core.mi.IMSdkContext"
    private const val SS_HTTP_CALL_CLASS = "com.bytedance.retrofit2.SsHttpCall"
    private const val SS_RESPONSE_CLASS = "com.bytedance.retrofit2.SsResponse"
    private const val RETROFIT_RESPONSE_CLASS = "com.bytedance.retrofit2.client.Response"
    private const val TYPED_INPUT_CLASS = "com.bytedance.retrofit2.mime.TypedInput"

    // 抖音 41.5.0 实测验证的处理器、同步转换与闪照控制器类名
    private const val RECALL_CMD_PROCESSOR_4150 = "X.1bEZ"
    private const val UPDATE_EXT_CMD_PROCESSOR_4150 = "X.1bEi"
    private const val CONVERT_UTILS_4150 = "X.1bFo"
    private const val ONCE_VIEW_MANAGER_4150 = "X.0iJI"
    private const val ONCE_VIEW_PIC_VH_CLASS = "com.ss.android.ugc.aweme.im.sdk.msgdetail.feed.IMOnceViewPictureFeedViewHolder"
    private const val ONCE_VIEW_VIDEO_VH_CLASS = "com.ss.android.ugc.aweme.im.sdk.msgdetail.feed.IMOnceViewVideoFeedViewHolder"
    private const val BASE_CONTENT_CLASS = "com.ss.android.ugc.aweme.im.sdk.chat.model.BaseContent"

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
        "a:s_async_hide_status",
        "s:once_view_count"
    )

    private val ONCE_VIEW_LOCAL_EXT_KEYS = setOf(
        "a:once_view_local_done",
        "a:once_ref_msg_recall"
    )

    private val BLOCKED_EXT_KEYS = RECALL_EXT_KEYS + ONCE_VIEW_DESTROY_EXT_KEYS

    private val ONCE_VIEW_CONTENT_CLASSES = listOf(
        "com.ss.android.ugc.aweme.im.sdk.chat.model.StoryPictureContent",
        "com.ss.android.ugc.aweme.im.sdk.chat.model.StoryVideoContent",
        "com.ss.android.ugc.aweme.im.sdk.chat.model.TextContent"
    )

    private val BLOCKED_READ_ONCE_PATHS = listOf(
        "/im/read_once/has_read",
        "/im/read_once/mark"
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hookedInputStatusClasses = Collections.synchronizedSet(HashSet<String>())

    @Volatile
    private var lastToastTimeMs: Long = 0L

    @Volatile
    private var targetApplication: Application? = null

    // 热路径内存配置缓存：避免在聊天列表主线程高频调用 getExt()/isRecalled() 时产生数千次跨进程 IPC 卡顿
    @Volatile
    private var lastConfigSyncMs: Long = 0L

    @Volatile
    private var cachedAntiRecall: Boolean = true

    @Volatile
    private var cachedIncludeSelf: Boolean = false

    @Volatile
    private var cachedShowToast: Boolean = true

    @Volatile
    private var cachedUnlockOnceView: Boolean = true

    @Volatile
    private var cachedDisableReadReceipt: Boolean = false

    @Volatile
    private var cachedDisableTyping: Boolean = false

    private const val CONFIG_CACHE_TTL_MS = 2000L

    private fun refreshConfigIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastConfigSyncMs < CONFIG_CACHE_TTL_MS) return
        lastConfigSyncMs = now
        cachedAntiRecall = ConfigManager.message.antiRecallEnabled.value
        cachedIncludeSelf = ConfigManager.message.antiRecallIncludeSelf.value
        cachedShowToast = ConfigManager.message.antiRecallShowToast.value
        cachedUnlockOnceView = ConfigManager.message.unlockOnceViewMedia.value
        cachedDisableReadReceipt = ConfigManager.message.disableReadReceipt.value
        cachedDisableTyping = ConfigManager.message.disableTypingStatus.value
    }

    private val isAntiRecallOn: Boolean
        get() {
            refreshConfigIfNeeded()
            return cachedAntiRecall
        }

    private val isIncludeSelfOn: Boolean
        get() {
            refreshConfigIfNeeded()
            return cachedIncludeSelf
        }

    private val isShowToastOn: Boolean
        get() {
            refreshConfigIfNeeded()
            return cachedShowToast
        }

    private val isUnlockOnceViewOn: Boolean
        get() {
            refreshConfigIfNeeded()
            return cachedUnlockOnceView
        }

    private val isDisableReadReceiptOn: Boolean
        get() {
            refreshConfigIfNeeded()
            return cachedDisableReadReceipt
        }

    private val isDisableTypingOn: Boolean
        get() {
            refreshConfigIfNeeded()
            return cachedDisableTyping
        }

    fun init(application: Application) {
        targetApplication = application
    }

    private val targetClassLoader: ClassLoader?
        get() = targetApplication?.classLoader

    override fun onHook() {
        installCommandProcessorAntiRecallHooks().onFailure {
            YLog.error("$TAG: failed to install command processor anti-recall hooks", it)
        }
        installConvertUtilsSyncProtectionHooks().onFailure {
            YLog.error("$TAG: failed to install convert utils sync protection hooks", it)
        }
        installMessageFallbackHooks().onFailure {
            YLog.error("$TAG: failed to install message fallback anti-recall hooks", it)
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

    /**
     * 核心源头拦截：在 RecallMsgCmdProcessor (X.1bEZ) 和 UpdateMessageExtCmdProcessor (X.1bEi)
     * 处理撤回/销毁指令之前直接丢弃，确保本地消息的 content / contentObj / msgType / SQLite 记录丝毫不受破坏。
     */
    private fun installCommandProcessorAntiRecallHooks(): Result<Unit> = runCatching {
        val loader = targetClassLoader ?: return@runCatching
        val cmdMsgCls = COMMAND_MESSAGE_CLASS.toClassOrNull(loader) ?: return@runCatching
        val msgBodyCls = MESSAGE_BODY_CLASS.toClassOrNull(loader) ?: return@runCatching
        val preSaveCls = COMMON_PRE_SAVE_DATA_CLASS.toClassOrNull(loader)

        // 1. RecallMsgCmdProcessor (X.1bEZ) — 专门处理 MESSAGE_TYPE_RECALL_MSG_COMMAND
        RECALL_CMD_PROCESSOR_4150.toClassOrNull(loader)?.let { recallProcCls ->
            recallProcCls.resolve().firstMethodOrNull {
                name = "f"
                parameters(Int::class, cmdMsgCls, msgBodyCls)
            }?.let { methodResolver ->
                val retType = methodResolver.self.returnType
                methodResolver.intercept {
                    if (isAntiRecallOn) {
                        YLog.info("$TAG: dropped RecallMsgCmdProcessor.f() at source")
                        showRecallToastDebounced()
                        return@intercept createEmptyCmdResult(retType)
                    }
                    proceed()
                }
            }

            if (preSaveCls != null) {
                recallProcCls.resolve().firstMethodOrNull {
                    name = "M1"
                    parameters(preSaveCls, msgBodyCls, cmdMsgCls)
                }?.intercept {
                    if (isAntiRecallOn) {
                        YLog.info("$TAG: dropped RecallMsgCmdProcessor.M1() at source")
                        showRecallToastDebounced()
                        return@intercept args.firstOrNull()
                    }
                    proceed()
                }
            }
            YLog.info("$TAG: hooked RecallMsgCmdProcessor (${recallProcCls.name})")
        }

        // 2. UpdateMessageExtCmdProcessor (X.1bEi) — 处理 MESSAGE_TYPE_UPDATE_MESSAGE_EXT（含撤回与阅后即焚销毁）
        UPDATE_EXT_CMD_PROCESSOR_4150.toClassOrNull(loader)?.let { updateProcCls ->
            updateProcCls.resolve().firstMethodOrNull {
                name = "f"
                parameters(Int::class, cmdMsgCls, msgBodyCls)
            }?.let { methodResolver ->
                val retType = methodResolver.self.returnType
                methodResolver.intercept {
                    if (!isAntiRecallOn && !isUnlockOnceViewOn) {
                        return@intercept proceed()
                    }
                    val cmdMsg = args.getOrNull(1)
                    val msgBody = args.getOrNull(2)
                    val hitType = detectBlockedCommandPayload(cmdMsg, msgBody)
                    if (shouldDropByHitType(hitType)) {
                        YLog.info("$TAG: dropped UpdateMessageExtCmdProcessor.f() hitType=$hitType")
                        if (hitType == HitType.RECALL) {
                            showRecallToastDebounced()
                        }
                        return@intercept createEmptyCmdResult(retType)
                    }
                    proceed()
                }
            }

            if (preSaveCls != null) {
                updateProcCls.resolve().firstMethodOrNull {
                    name = "M1"
                    parameters(preSaveCls, msgBodyCls, cmdMsgCls)
                }?.intercept {
                    if (!isAntiRecallOn && !isUnlockOnceViewOn) {
                        return@intercept proceed()
                    }
                    val msgBody = args.getOrNull(1)
                    val cmdMsg = args.getOrNull(2)
                    val hitType = detectBlockedCommandPayload(cmdMsg, msgBody)
                    if (shouldDropByHitType(hitType)) {
                        YLog.info("$TAG: dropped UpdateMessageExtCmdProcessor.M1() hitType=$hitType")
                        if (hitType == HitType.RECALL) {
                            showRecallToastDebounced()
                        }
                        return@intercept args.firstOrNull()
                    }
                    proceed()
                }
            }
            YLog.info("$TAG: hooked UpdateMessageExtCmdProcessor (${updateProcCls.name})")
        }
    }

    /**
     * 后台切回前台批量拉取同步防覆盖（ConvertUtils: X.1bFo）：
     * 当抖音挂在后台期间对方撤回消息，切回前台时 IM SDK 会走批量拉取同步并调用 ConvertUtils 将服务端返回的
     * MessageBody（含 s:is_recalled / Recall Content Hided / a:s_rip_media）覆盖到本地已有 Message 上。
     * 拦截所有 (..., Message, MessageBody, ...) -> Message 转换方法：只要本地已有原消息，直接原样返回 localMsg。
     */
    private fun installConvertUtilsSyncProtectionHooks(): Result<Unit> = runCatching {
        val loader = targetClassLoader ?: return@runCatching
        val convertCls = CONVERT_UTILS_4150.toClassOrNull(loader) ?: return@runCatching
        val messageCls = MESSAGE_CLASS.toClassOrNull(loader) ?: return@runCatching
        val msgBodyCls = MESSAGE_BODY_CLASS.toClassOrNull(loader) ?: return@runCatching

        var hookedCount = 0
        convertCls.declaredMethods
            .filter { m ->
                m.returnType == messageCls &&
                    m.parameterTypes.contains(messageCls) &&
                    m.parameterTypes.contains(msgBodyCls)
            }
            .forEach { method ->
                val msgIndex = method.parameterTypes.indexOf(messageCls)
                val bodyIndex = method.parameterTypes.indexOf(msgBodyCls)
                val paramTypes = method.parameterTypes

                convertCls.resolve().firstMethodOrNull {
                    name = method.name
                    parameters(*paramTypes)
                }?.intercept {
                    if (!isAntiRecallOn && !isUnlockOnceViewOn) {
                        return@intercept proceed()
                    }
                    val localMsg = args.getOrNull(msgIndex)
                    val svrBody = args.getOrNull(bodyIndex)
                    if (localMsg != null && svrBody != null) {
                        val hitType = detectBlockedCommandPayload(null, svrBody)
                        val isHided = hitType == HitType.NONE &&
                            isAntiRecallOn &&
                            runCatching { svrBody.toString().contains(RECALL_HIDED_KEYWORD) }.getOrDefault(false)

                        if (shouldDropByHitType(hitType) || isHided) {
                            YLog.info("$TAG: preserved localMsg in ConvertUtils.${method.name}() hitType=$hitType isHided=$isHided")
                            if (hitType == HitType.RECALL || isHided) {
                                showRecallToastDebounced()
                            }
                            return@intercept localMsg
                        }
                    }
                    proceed()
                }
                hookedCount++
            }
        YLog.info("$TAG: hooked $hookedCount ConvertUtils sync-protection methods on ${convertCls.name}")
    }

    /**
     * 轻量兜底 Hook：不修改 contentObj，避免破坏 Gson 序列化导致显示 "null"。
     */
    private fun installMessageFallbackHooks(): Result<Unit> = runCatching {
        val loader = targetClassLoader ?: return@runCatching
        val messageClass = MESSAGE_CLASS.toClass(loader)
        val extField = findFieldOrNull(messageClass, "ext")
        val localExtField = findFieldOrNull(messageClass, "localExt")
        val contentField = findFieldOrNull(messageClass, "content")
        val isSelfMethod = findMethodOrNull(messageClass, "isSelf")

        // 1. Message.isRecalled()（极速短路：非撤回消息零反射、零 IPC）
        messageClass.resolve().firstMethod {
            name = "isRecalled"
            emptyParameters()
        }.intercept {
            val original = proceed() as? Boolean ?: false
            if (!original || !isAntiRecallOn) {
                return@intercept original
            }
            if (!isIncludeSelfOn && isSelfMessage(instance, isSelfMethod)) {
                return@intercept true
            }
            val content = readStringField(instance, contentField)
            if (content != null && content.contains(RECALL_HIDED_KEYWORD)) {
                return@intercept true
            }
            val ext = readExtField(instance, extField)
            if (ext != null && stripBlockedKeys(ext)) {
                ext[EXT_PREVENT_MARK] = "true"
                readExtField(instance, localExtField)?.put(EXT_PREVENT_MARK, "true")
            }
            false
        }

        // 2. Message.getExt()（极速短路：仅当 Map 非空且真的命中受控键时才触发反射检查）
        messageClass.resolve().firstMethodOrNull {
            name = "getExt"
            emptyParameters()
        }?.intercept {
            @Suppress("UNCHECKED_CAST")
            val ext = proceed() as? MutableMap<String, String> ?: return@intercept null
            if (ext.isEmpty()) return@intercept ext
            val antiRecall = isAntiRecallOn
            val unlockOnce = isUnlockOnceViewOn
            if (!antiRecall && !unlockOnce) return@intercept ext

            if (hasAnyActiveBlockedKey(ext, antiRecall, unlockOnce)) {
                val content = readStringField(instance, contentField)
                val skip = content != null && content.contains(RECALL_HIDED_KEYWORD)
                if (!skip && (isIncludeSelfOn || !isSelfMessage(instance, isSelfMethod))) {
                    if (stripBlockedKeysFast(ext, antiRecall, unlockOnce)) {
                        ext[EXT_PREVENT_MARK] = "true"
                        readExtField(instance, localExtField)?.put(EXT_PREVENT_MARK, "true")
                    }
                }
            }
            ext
        }

        // 3. Message.getExtValue(String)（先查 O(1) key 集合，普通 key 零开销直接放行）
        messageClass.resolve().firstMethodOrNull {
            name = "getExtValue"
            parameters(String::class)
        }?.intercept {
            val key = args.firstOrNull() as? String
            if (key != null && key in BLOCKED_EXT_KEYS && isKeyBlockedByConfig(key)) {
                val content = readStringField(instance, contentField)
                if (content == null || !content.contains(RECALL_HIDED_KEYWORD)) {
                    if (isIncludeSelfOn || !isSelfMessage(instance, isSelfMethod)) {
                        return@intercept null
                    }
                }
            }
            proceed()
        }

        // 4. GlobalMsgObserver.onRecallMessage(Message)
        GLOBAL_MSG_OBSERVER_CLASS.toClassOrNull(loader)?.resolve()?.firstMethodOrNull {
            name = "onRecallMessage"
            parameters(messageClass)
        }?.intercept {
            if (!isAntiRecallOn) {
                return@intercept proceed()
            }
            val message = args.firstOrNull() ?: return@intercept proceed()
            if (!isIncludeSelfOn && isSelfMessage(message, isSelfMethod)) {
                return@intercept proceed()
            }
            val content = readStringField(message, contentField)
            if (content != null && content.contains(RECALL_HIDED_KEYWORD)) {
                return@intercept proceed()
            }
            readExtField(message, extField)?.let {
                stripBlockedKeys(it)
                it[EXT_PREVENT_MARK] = "true"
            }
            showRecallToastDebounced()
            null
        }

        YLog.info("$TAG: message fallback hooks installed")
    }

    private fun installUnlockOnceViewMediaHooks(): Result<Unit> = runCatching {
        val loader = targetClassLoader ?: return@runCatching
        val messageCls = MESSAGE_CLASS.toClassOrNull(loader)

        // 0. 精准 Hook 抖音 41.5.0 闪照核心管理器 X.0iJI：
        //    - LJI(Message): 浏览闪照时同时写本地 a:once_view_local_done="1" 并上报服务端 -> 直接拦截
        //    - LJII(Message, Boolean): 写入 a:once_view_local_done -> 当传入 true 时直接拦截
        //    - LIZJ(Message): 读取 s:once_view_count 查看次数 -> 恒返回 0
        //    - LJ(Message): 读取 a:once_ref_msg_recall -> 恒返回 false
        if (messageCls != null) {
            ONCE_VIEW_MANAGER_4150.toClassOrNull(loader)?.let { onceMgrCls ->
                onceMgrCls.resolve().firstMethodOrNull {
                    name = "LJI"
                    parameters(messageCls)
                }?.intercept {
                    if (isUnlockOnceViewOn) {
                        YLog.info("$TAG: blocked OnceViewManager.LJI() (mark viewed + server report)")
                        return@intercept null
                    }
                    proceed()
                }

                onceMgrCls.resolve().firstMethodOrNull {
                    name = "LJII"
                    parameters(messageCls, Boolean::class)
                }?.intercept {
                    val markDone = args.getOrNull(1) as? Boolean ?: false
                    if (isUnlockOnceViewOn && markDone) {
                        YLog.info("$TAG: blocked OnceViewManager.LJII(true) (a:once_view_local_done)")
                        return@intercept null
                    }
                    proceed()
                }

                onceMgrCls.resolve().firstMethodOrNull {
                    name = "LIZJ"
                    parameters(messageCls)
                }?.intercept {
                    if (isUnlockOnceViewOn) {
                        return@intercept 0
                    }
                    proceed()
                }

                onceMgrCls.resolve().firstMethodOrNull {
                    name = "LJ"
                    parameters(messageCls)
                }?.intercept {
                    if (isUnlockOnceViewOn) {
                        return@intercept false
                    }
                    proceed()
                }
                YLog.info("$TAG: hooked OnceViewManager (${onceMgrCls.name}) LJI/LJII/LIZJ/LJ")
            }

            // 同步清理 Message.getLocalExt() / getLocalExtValue() 中的 a:once_view_local_done（极速短路）
            messageCls.resolve().firstMethodOrNull {
                name = "getLocalExt"
                emptyParameters()
            }?.intercept {
                @Suppress("UNCHECKED_CAST")
                val localExt = proceed() as? MutableMap<String, String> ?: return@intercept null
                if (!localExt.isEmpty() && isUnlockOnceViewOn) {
                    if (localExt.containsKey("a:once_view_local_done")) localExt.remove("a:once_view_local_done")
                    if (localExt.containsKey("a:once_ref_msg_recall")) localExt.remove("a:once_ref_msg_recall")
                }
                localExt
            }

            messageCls.resolve().firstMethodOrNull {
                name = "getLocalExtValue"
                parameters(String::class)
            }?.intercept {
                val key = args.firstOrNull() as? String
                if (key != null && key in ONCE_VIEW_LOCAL_EXT_KEYS && isUnlockOnceViewOn) {
                    return@intercept null
                }
                proceed()
            }
        }

        // 1. 解除 StoryPictureContent / StoryVideoContent / TextContent 的 isOnceView 标记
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
                        if (obj != null && isUnlockOnceViewOn && contentCls.isInstance(obj)) {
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

        // 2. 拦截 /im/read_once/has_read 与 /im/read_once/mark 上报（返回构造的 SsResponse，不抛异常避免回退执行原方法）
        SS_HTTP_CALL_CLASS.toClassOrNull(loader)?.let { callCls ->
            val requestMethod = findMethodOrNull(callCls, "request")
            callCls.resolve().firstMethodOrNull {
                name = "enqueue"
            }?.intercept {
                if (isUnlockOnceViewOn) {
                    val blockedUrl = getBlockedReadOnceUrl(instance, requestMethod)
                    if (blockedUrl != null) {
                        YLog.info("$TAG: blocked read_once enqueue report: $blockedUrl")
                        return@intercept null
                    }
                }
                proceed()
            }
            callCls.resolve().firstMethodOrNull {
                name = "execute"
                emptyParameters()
            }?.intercept {
                if (isUnlockOnceViewOn) {
                    val blockedUrl = getBlockedReadOnceUrl(instance, requestMethod)
                    if (blockedUrl != null) {
                        val stubResponse = createBlockedSsResponse(loader, blockedUrl)
                        if (stubResponse != null) {
                            YLog.info("$TAG: blocked read_once execute report cleanly: $blockedUrl")
                            return@intercept stubResponse
                        }
                        YLog.warn("$TAG: failed to construct stub SsResponse for $blockedUrl")
                    }
                }
                proceed()
            }
        }

        // 3. 清除 FLAG_SECURE，允许自由截屏与录屏
        Window::class.java.resolve().firstMethodOrNull {
            name = "setFlags"
            parameters(Int::class, Int::class)
        }?.intercept {
            val flags = args.getOrNull(0) as? Int
            val mask = args.getOrNull(1) as? Int
            if (flags != null && mask != null && (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0 && isUnlockOnceViewOn) {
                val newFlags = flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                return@intercept proceed(arrayOf(newFlags, mask))
            }
            proceed()
        }

        Window::class.java.resolve().firstMethodOrNull {
            name = "addFlags"
            parameters(Int::class)
        }?.intercept {
            val flags = args.firstOrNull() as? Int
            if (flags != null && (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0 && isUnlockOnceViewOn) {
                val newFlags = flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                return@intercept proceed(arrayOf(newFlags))
            }
            proceed()
        }

        // 4. 恢复闪照/闪视频浏览页的抖音原生下载按钮与长按保存权限
        if (messageCls != null) {
            val baseContentCls = BASE_CONTENT_CLASS.toClassOrNull(loader)
            ONCE_VIEW_PIC_VH_CLASS.toClassOrNull(loader)?.let { picVhCls ->
                listOf("LJ", "LJJIJL", "LJJIZ").forEach { boolMethod ->
                    picVhCls.resolve().firstMethodOrNull {
                        name = boolMethod
                        emptyParameters()
                    }?.intercept {
                        if (isUnlockOnceViewOn) return@intercept true
                        proceed()
                    }
                }
                if (baseContentCls != null) {
                    picVhCls.resolve().firstMethodOrNull {
                        name = "LIZIZ"
                        parameters(messageCls, baseContentCls)
                    }?.intercept {
                        val res = proceed()
                        if (isUnlockOnceViewOn) {
                            restoreStoryDetailActionButtons(instance)
                        }
                        res
                    }
                }
                YLog.info("$TAG: hooked IMOnceViewPictureFeedViewHolder native download button")
            }

            ONCE_VIEW_VIDEO_VH_CLASS.toClassOrNull(loader)?.let { videoVhCls ->
                videoVhCls.resolve().firstMethodOrNull {
                    name = "LJJJJ"
                    emptyParameters()
                }?.intercept {
                    if (isUnlockOnceViewOn) return@intercept true
                    proceed()
                }
                if (baseContentCls != null) {
                    videoVhCls.resolve().firstMethodOrNull {
                        name = "LIZIZ"
                        parameters(messageCls, baseContentCls)
                    }?.intercept {
                        val res = proceed()
                        if (isUnlockOnceViewOn) {
                            restoreStoryDetailActionButtons(instance)
                        }
                        res
                    }
                }
                YLog.info("$TAG: hooked IMOnceViewVideoFeedViewHolder native download button")
            }
        }

        YLog.info("$TAG: unlock once-view media hooks installed")
    }

    private fun restoreStoryDetailActionButtons(viewHolder: Any) {
        runCatching {
            val actionView = findFieldInHierarchy(viewHolder.javaClass, "s")?.get(viewHolder) ?: return
            listOf("b", "d").forEach { fieldName ->
                val btn = findFieldInHierarchy(actionView.javaClass, fieldName)?.get(actionView) as? View
                if (btn != null && btn.visibility != View.VISIBLE) {
                    btn.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun findFieldInHierarchy(cls: Class<*>, name: String): Field? {
        var cur: Class<*>? = cls
        while (cur != null && cur != Any::class.java) {
            runCatching {
                return cur.getDeclaredField(name).apply { isAccessible = true }
            }
            cur = cur.superclass
        }
        return null
    }

    private fun installDisableReadReceiptHook(): Result<Unit> = runCatching {
        val loader = targetClassLoader ?: return@runCatching
        val modelClass = CONVERSATION_LIST_MODEL_CLASS.toClassOrNull(loader) ?: return@runCatching
        modelClass.resolve().firstMethodOrNull {
            name = "markConversationRead"
            parameters(String::class)
        }?.intercept {
            if (isDisableReadReceiptOn) {
                return@intercept null
            }
            proceed()
        }
        modelClass.resolve().firstMethodOrNull {
            name = "markConversationRead"
            parameters(String::class, Long::class)
        }?.intercept {
            if (isDisableReadReceiptOn) {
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
                        if (isDisableTypingOn) {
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

    private enum class HitType {
        NONE,
        RECALL,
        ONCE_VIEW_DESTROY
    }

    private fun detectBlockedCommandPayload(cmdMsg: Any?, msgBody: Any?): HitType {
        val dump = buildString {
            runCatching { if (cmdMsg != null) append(cmdMsg.toString()) }
            runCatching { if (msgBody != null) append(msgBody.toString()) }
        }
        if (dump.isEmpty()) return HitType.NONE
        if (RECALL_EXT_KEYS.any { dump.contains(it) }) {
            return HitType.RECALL
        }
        if (ONCE_VIEW_DESTROY_EXT_KEYS.any { dump.contains(it) }) {
            return HitType.ONCE_VIEW_DESTROY
        }
        return HitType.NONE
    }

    private fun shouldDropByHitType(hitType: HitType): Boolean = when (hitType) {
        HitType.RECALL -> isAntiRecallOn
        HitType.ONCE_VIEW_DESTROY -> isUnlockOnceViewOn || isAntiRecallOn
        HitType.NONE -> false
    }

    private fun createEmptyCmdResult(returnType: Class<*>): Any? = runCatching {
        returnType.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    }.getOrNull()

    private fun isKeyBlockedByConfig(key: String): Boolean {
        if (key in RECALL_EXT_KEYS && isAntiRecallOn) return true
        if (key in ONCE_VIEW_DESTROY_EXT_KEYS && (isUnlockOnceViewOn || isAntiRecallOn)) return true
        return false
    }

    private fun hasAnyActiveBlockedKey(
        map: Map<String, String>,
        antiRecall: Boolean,
        unlockOnce: Boolean
    ): Boolean {
        if (antiRecall) {
            for (key in RECALL_EXT_KEYS) {
                if (map.containsKey(key)) return true
            }
        }
        if (unlockOnce || antiRecall) {
            for (key in ONCE_VIEW_DESTROY_EXT_KEYS) {
                if (map.containsKey(key)) return true
            }
        }
        return false
    }

    private fun stripBlockedKeysFast(
        map: MutableMap<String, String>,
        antiRecall: Boolean,
        unlockOnce: Boolean
    ): Boolean {
        var matched = false
        if (antiRecall) {
            for (key in RECALL_EXT_KEYS) {
                if (map.remove(key) != null) matched = true
            }
        }
        if (unlockOnce || antiRecall) {
            for (key in ONCE_VIEW_DESTROY_EXT_KEYS) {
                if (map.remove(key) != null) matched = true
            }
        }
        return matched
    }

    private fun stripBlockedKeys(map: MutableMap<String, String>): Boolean =
        stripBlockedKeysFast(map, isAntiRecallOn, isUnlockOnceViewOn)

    private fun getBlockedReadOnceUrl(callObj: Any, requestMethod: Method?): String? = runCatching {
        val request = requestMethod?.invoke(callObj) ?: return@runCatching null
        val getUrlMethod = findMethodOrNull(request.javaClass, "getUrl") ?: return@runCatching null
        val url = getUrlMethod.invoke(request) as? String ?: return@runCatching null
        if (BLOCKED_READ_ONCE_PATHS.any { url.contains(it) }) url else null
    }.getOrNull()

    private fun createBlockedSsResponse(loader: ClassLoader, url: String): Any? = runCatching {
        val ssResponseCls = SS_RESPONSE_CLASS.toClassOrNull(loader) ?: return@runCatching null
        val rawResponseCls = RETROFIT_RESPONSE_CLASS.toClassOrNull(loader) ?: return@runCatching null
        val typedInputCls = TYPED_INPUT_CLASS.toClassOrNull(loader) ?: return@runCatching null

        val rawCtor = rawResponseCls.getDeclaredConstructor(
            String::class.java,
            Int::class.javaPrimitiveType,
            String::class.java,
            List::class.java,
            typedInputCls
        ).apply { isAccessible = true }
        val rawResponse = rawCtor.newInstance(url, 403, "Blocked", emptyList<Any>(), null)

        val ssCtor = ssResponseCls.getDeclaredConstructor(
            rawResponseCls,
            Any::class.java,
            typedInputCls
        ).apply { isAccessible = true }
        ssCtor.newInstance(rawResponse, null, null)
    }.onFailure {
        YLog.error("$TAG: failed to create stub SsResponse", it)
    }.getOrNull()

    @Suppress("UNCHECKED_CAST")
    private fun readExtField(message: Any, field: Field?): MutableMap<String, String>? = runCatching {
        field?.get(message) as? MutableMap<String, String>
    }.getOrNull()

    private fun readStringField(message: Any, field: Field?): String? = runCatching {
        field?.get(message) as? String
    }.getOrNull()

    private fun isSelfMessage(message: Any, isSelfMethod: Method?): Boolean = runCatching {
        isSelfMethod?.invoke(message) as? Boolean ?: false
    }.getOrDefault(false)

    private fun showRecallToastDebounced() {
        if (!isShowToastOn) return
        val now = System.currentTimeMillis()
        if (now - lastToastTimeMs < 1500L) return
        lastToastTimeMs = now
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
