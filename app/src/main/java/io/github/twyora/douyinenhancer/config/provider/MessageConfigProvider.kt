package io.github.twyora.douyinenhancer.config.provider

import io.github.twyora.douyinenhancer.config.kvstorage.IKVStorage
import io.github.twyora.douyinenhancer.config.rule.IRule

class MessageConfigProvider(
    kvConfig: IKVStorage,
    ruleContextProvider: () -> IRule.Context = {
        IRule.Context(hiddenFeatureEnabled = true)
    }
) : AbsConfigProvider(kvConfig, ruleContextProvider) {
    val antiRecallEnabled = configItem("msg_anti_recall_enabled", true)
    val antiRecallIncludeSelf = configItem("msg_anti_recall_include_self", false)
    val antiRecallAppendTag = configItem("msg_anti_recall_append_tag", true)
    val antiRecallShowToast = configItem("msg_anti_recall_show_toast", true)
    val unlockOnceViewMedia = configItem("msg_unlock_once_view_media", true)
    val disableReadReceipt = configItem("msg_disable_read_receipt", false)
    val disableTypingStatus = configItem("msg_disable_typing_status", false)
}
