package com.sven.cardesk.order;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class AccessibilityNodeUtils {
    public static List<NodeTextLineInfo> extractSortedTexts(AccessibilityNodeInfo root) {

        List<NodeTextInfo> list = new ArrayList<>();

        collectNodeInfos(root, list);

        sortNodeInfos(list);

        List<NodeTextLineInfo> lists = groupByRows(list);

        return lists;
    }


    public static void collectNodeInfos(
            AccessibilityNodeInfo node,
            List<NodeTextInfo> outList
    ) {
        if (node == null) return;

        Rect rect = new Rect();
        node.getBoundsInScreen(rect);

        CharSequence text = node.getText();
        CharSequence desc = node.getContentDescription();

        String value = null;

        if (text != null && text.length() > 0) {
            value = text.toString();
        } else if (desc != null && desc.length() > 0) {
            value = desc.toString();
        }

        if (value != null && !rect.isEmpty()) {
            outList.add(new NodeTextInfo(value, rect));
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            collectNodeInfos(child, outList);
        }
    }


    public static void sortNodeInfos(List<NodeTextInfo> list) {
        final int ROW_THRESHOLD = 20; // 行容差，可调整

        Collections.sort(list, (a, b) -> {

            int dy = a.rect.centerY() - b.rect.centerY();

            // top 相近，认为同一行
            if (Math.abs(dy) < ROW_THRESHOLD) {
                return a.rect.left - b.rect.left;
            }

            return dy;
        });
    }

    public static List<NodeTextLineInfo> groupByRows(List<NodeTextInfo> sortedList) {
        List<NodeTextLineInfo> rows = new ArrayList<>();

        final int ROW_THRESHOLD = 20; // 行容差

        for (NodeTextInfo current : sortedList) {
            if (rows.isEmpty()) {
                NodeTextLineInfo nodeTextLineInfo = new NodeTextLineInfo();
                nodeTextLineInfo.lineText += current.text;
                nodeTextLineInfo.list.add(current);
                rows.add(nodeTextLineInfo);
                continue;
            }

            NodeTextLineInfo lastRow = rows.get(rows.size() - 1);
            NodeTextInfo firstInRow = lastRow.list.get(0);

            // 判断是否属于同一行
            if (Math.abs(current.rect.centerY() - firstInRow.rect.centerY()) < ROW_THRESHOLD) {
                lastRow.lineText += current.text;
                lastRow.list.add(current);
            } else {
                NodeTextLineInfo nodeTextLineInfo = new NodeTextLineInfo();
                nodeTextLineInfo.lineText += current.text;
                nodeTextLineInfo.list.add(current);
                rows.add(nodeTextLineInfo);
            }
        }
        return rows;
    }

}
