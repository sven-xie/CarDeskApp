package com.sven.cardesk.order

/**
 * 订单文案匹配工具。
 *
 * 关键字需要按顺序出现在文本中（允许中间夹杂其它字符），用于兼容 OCR 结果里的
 * 噪声字符和平台文案差异。实现与 CarPhoneExtention 中的同名工具保持一致。
 */
object MyRobotOrderHelper {

    /**
     * 判断 [keywords] 中的字符是否按顺序出现在 [text] 中。
     *
     * @return 任一参数为空时返回 false；[keywords] 为空字符串时返回 true。
     */
    @JvmStatic
    fun isKeywordsInOrder(text: String?, keywords: String?): Boolean {
        if (text == null || keywords == null) {
            return false
        }
        var lastIndex = -1
        for (keyword in keywords) {
            // 从上次找到的位置之后开始找
            val index = text.indexOf(keyword, lastIndex + 1)
            if (index == -1) {
                // 只要有一个关键词没按顺序出现，直接失败
                return false
            }
            lastIndex = index
        }
        return true
    }
}
