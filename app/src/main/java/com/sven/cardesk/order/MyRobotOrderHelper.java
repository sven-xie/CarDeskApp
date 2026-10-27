package com.sven.cardesk.order;

public class MyRobotOrderHelper {

    public static boolean isKeywordsInOrder(String text, String keywords) {
        if (text == null || keywords == null) {
            return false;
        }
        int lastIndex = -1;
        for (char kw : keywords.toCharArray()) {
            // 从上次找到的位置之后开始找
            int idx = text.indexOf(kw, lastIndex + 1);
            if (idx == -1) {
                return false; // 只要有一个关键词没按顺序出现，直接失败
            }
            lastIndex = idx;
        }
        return true;
    }
}
