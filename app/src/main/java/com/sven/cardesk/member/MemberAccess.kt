package com.sven.cardesk.member

import android.content.Context

/**
 * 会员权益判断。
 *
 * 语音助手属于会员权益：
 * - showPayStatus=1：非会员不能使用语音助手；
 * - showPayStatus=0：不要求购买会员，非会员可使用，但服务端按天限制次数
 *   （AI 回答 20 次、列车 2 次、航班 2 次），会员不限次数。
 */
object MemberAccess {

    const val MEMBER_REQUIRED_MESSAGE = "语音助手为会员专属功能，请先开通会员"

    /** 当前用户会员是否在有效期内（含免费试用）。 */
    fun isMember(context: Context): Boolean =
        MemberStore.isActive(MemberStore.get(context))

    /** 服务端是否要求购买会员（showPayStatus=1）。 */
    fun isShowPayStatus(context: Context): Boolean =
        MemberRepository.showPayStatus(context) == 1

    /** 当前是否可以使用语音助手。 */
    fun canUseVoiceAssistant(context: Context): Boolean =
        !isShowPayStatus(context) || isMember(context)
}
