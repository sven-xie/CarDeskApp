package com.sven.cardesk.order;

import com.sven.cardesk.data.BaseBean;

import java.util.ArrayList;
import java.util.List;

public class NodeTextLineInfo extends BaseBean {
    public String lineText = "";
    public List<NodeTextInfo> list = new ArrayList<>();

    public NodeTextLineInfo() {
    }

    public NodeTextLineInfo(String lineText, List<NodeTextInfo> list) {
        this.lineText = lineText;
        this.list = list;
    }

    @Override
    public String toString() {
        return "lineText=" + lineText + ", list=" + list;
    }
}