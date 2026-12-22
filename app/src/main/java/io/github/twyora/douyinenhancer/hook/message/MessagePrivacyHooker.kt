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
import org.json.JSONObject

/**
 * 抖音 41.5.0+ 消息与隐私增强 Hook：
 * 1. 消息防撤回：
 *    - com.bytedance.im.core.model.Message.isRecalled()（兼容 s:is_recalled 与 s:recalled）
 *    - com.bytedance.im.core.model.Message.setContent(String)（防止 Recall Content Hided 覆写）
 *    - com.bytedance.im.core.model.Message.getContent()（文本消息可选追加 [已撤回]）
 *    - com.ss.android.ugc.aweme.im.sdk.chat.GlobalMsgObserver.onRecallMessage(Message)（阻断撤回回调与可选轻提示）
 * 2. 禁用已读回执：
 *    - com.bytedance.im.core.model.ConversationListModel.markConversationRead(...)
 * 3. 禁用输入状态上报：
 *    - 动态拦截 IABDepend 实现类的 enableSendInputStatus()
 */
@HookOnMainProcess
object MessagePrivacyHooker : DouyinBaseHooker() {
    private val TAG = this::class.simpleName

    private const val MESSAGE_CLASS = "com.bytedance.im.core.model.Message"
    private const val GLOBAL_MSG_OBSERVER_CLASS = "com.ss.android.ugc.aweme.im.sdk.chat.GlobalMsgObserver"
    private const val CONVERSATION_LIST_MODEL_CLASS = "com.bytedance.im.core.model.ConversationListModel"
    private const val IM_SDK_CONTEXT_CLASS = "com.bytedance.im.core.mi.IMSdkContext"

    private const val EXT_IS_RECALLED = "s:is_recalled"
    private const val EXT_RECALLED = "s:recalled"
    private const val EXT_PREVENT_MARK = "dy_anti_recall"
    private const val RECALL_HIDED_KEYWORD = "Recall Content Hided"
    private const val RECALLED_SUFFIX = " [已撤回]"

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
        val getExtMethod = findMethodOrNull(messageClass, "getExt")
        val getLocalExtMethod = findMethodOrNull(messageClass, "getLocalExt")
        val isSelfMethod = findMethodOrNull(messageClass, "isSelf")
        val getContentMethod = findMethodOrNull(messageClass, "getContent")
        val getUuidMethod = findMethodOrNull(messageClass, "getUuid")

        // 1. Message.isRecalled()
        messageClass.resolve().firstMethod {
            name = "isRecalled"
            emptyParameters()
        }.intercept {
            val original = proceed() as? Boolean ?: false
            if (!ConfigManager.message.antiRecallEnabled.value) {
                return@intercept original
            }

            val ext = getExtMap(instance, getExtMethod)
            val hasRecallKey = hasRecallFlag(ext)
            if (!original && !hasRecallKey) {
                return@intercept false
            }

            if (!ConfigManager.message.antiRecallIncludeSelf.value && isSelfMessage(instance, isSelfMethod)) {
                return@intercept original
            }

            val content = runCatching { getContentMethod?.invoke(instance) as? String }.getOrNull()
            if (content != null && content.contains(RECALL_HIDED_KEYWORD)) {
                return@intercept original
            }

            markPrevented(instance, ext, getLocalExtMethod)
            false
        }

        // 2. Message.setContent(String)
        messageClass.resolve().firstMethodOrNull {
            name = "setContent"
            parameters(String::class)
        }?.intercept {
            if (ConfigManager.message.antiRecallEnabled.value) {
                val newContent = args.firstOrNull() as? String
                if (newContent != null && newContent.contains(RECALL_HIDED_KEYWORD)) {
                    val oldContent = runCatching { getContentMethod?.invoke(instance) as? String }.getOrNull()
                    if (!oldContent.isNullOrBlank() && !oldContent.contains(RECALL_HIDED_KEYWORD)) {
                        YLog.debug("$TAG: blocked overwriting message content with Recall Content Hided")
                        return@intercept null
                    }
                }
            }
            proceed()
        }

        // 3. Message.getContent()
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
            if (!isPrevented(instance, getExtMethod, getLocalExtMethod)) {
                return@intercept content
            }
            appendRecalledSuffixToJsonText(content)
        }

        // 4. GlobalMsgObserver.onRecallMessage(Message)
        GLOBAL_MSG_OBSERVER_CLASS.toClassOrNull(loader)?.resolve()?.firstMethodOrNull {
            name = "onRecallMessage"
            parameters(messageClass)
        }?.intercept {
            if (!ConfigManager.message.antiRecallEnabled.value) {
                return@intercept proceed()
            }

            val message = args.firstOrNull() ?: return@intercept proceed()
            if (!ConfigManager.message.antiRecallIncludeSelf.value && isSelfMessage(message, isSelfMethod)) {
                return@intercept proceed()
            }

            val content = runCatching { getContentMethod?.invoke(message) as? String }.getOrNull()
            if (content != null && content.contains(RECALL_HIDED_KEYWORD)) {
                return@intercept proceed()
            }

            val ext = getExtMap(message, getExtMethod)
            markPrevented(message, ext, getLocalExtMethod)

            val uuid = runCatching { getUuidMethod?.invoke(message) as? String }.getOrNull()
            YLog.info("$TAG: intercepted recall message, uuid=$uuid")
            if (ConfigManager.message.antiRecallShowToast.value) {
                showRecallToastOnce(uuid)
            }
            null
        }

        YLog.info("$TAG: message anti-recall hooks installed")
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
    private fun getExtMap(message: Any, method: Method?): MutableMap<String, String>? = runCatching {
        method?.invoke(message) as? MutableMap<String, String>
    }.getOrNull()

    private fun hasRecallFlag(ext: Map<String, String>?): Boolean {
        if (ext == null) return false
        return ext[EXT_IS_RECALLED] == "true" ||
            ext[EXT_RECALLED] == "true" ||
            ext.containsKey(EXT_IS_RECALLED) ||
            ext.containsKey(EXT_RECALLED)
    }

    private fun markPrevented(
        message: Any,
        ext: MutableMap<String, String>?,
        getLocalExtMethod: Method?
    ) {
        runCatching {
            ext?.remove(EXT_IS_RECALLED)
            ext?.remove(EXT_RECALLED)
            ext?.put(EXT_PREVENT_MARK, "true")
        }
        runCatching {
            val localExt = getExtMap(message, getLocalExtMethod)
            localExt?.put(EXT_PREVENT_MARK, "true")
        }
    }

    private fun isPrevented(
        message: Any,
        getExtMethod: Method?,
        getLocalExtMethod: Method?
    ): Boolean {
        val ext = getExtMap(message, getExtMethod)
        if (ext?.get(EXT_PREVENT_MARK) == "true") return true
        val localExt = getExtMap(message, getLocalExtMethod)
        return localExt?.get(EXT_PREVENT_MARK) == "true"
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

    private fun findMethodOrNull(cls: Class<*>, name: String, vararg paramTypes: Class<*>): Method? =
        runCatching {
            cls.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
        }.recoverCatching {
            cls.getMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrNull()
}
