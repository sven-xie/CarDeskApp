package com.sven.cardesk.order;

import android.graphics.Rect;

import com.sven.cardesk.data.BaseBean;

public class NodeTextInfo extends BaseBean {
    public String text;
    public Rect rect;
    public float score = 1.0F;

    public NodeTextInfo(String text, Rect rect) {
        this.text = text;
        this.rect = rect;
    }

    public NodeTextInfo(String text, Rect rect, float score) {
        this.text = text;
        this.rect = rect;
        this.score = score;
    }

    @Override
    public String toString() {
        return "text=" + text + ", rect=" + rect.toShortString() + ", score=" + score;
    }
}