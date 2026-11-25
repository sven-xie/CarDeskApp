package com.sven.cardesk.widget;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;

import androidx.appcompat.widget.AppCompatTextView;

import com.sven.cardesk.R;

public class StrokeTextView extends AppCompatTextView {

    private Paint strokePaint;
    private float strokeWidth = 2f;
    private int strokeColor = Color.BLACK;
    private int fillColor = Color.WHITE;
    private boolean isStrokeEnabled = true;

    public StrokeTextView(Context context) {
        super(context);
        init(null);
    }

    public StrokeTextView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(attrs);
    }

    public StrokeTextView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(attrs);
    }

    private void init(AttributeSet attrs) {
        // 获取自定义属性
        if (attrs != null) {
            TypedArray typedArray = getContext().obtainStyledAttributes(attrs, R.styleable.StrokeTextView);

            strokeWidth = typedArray.getDimension(R.styleable.StrokeTextView_strokeWidth, 2f);
            strokeColor = typedArray.getColor(R.styleable.StrokeTextView_strokeColor, Color.BLACK);
            fillColor = typedArray.getColor(R.styleable.StrokeTextView_fillColor, Color.WHITE);
            isStrokeEnabled = typedArray.getBoolean(R.styleable.StrokeTextView_strokeEnabled, true);

            typedArray.recycle();
        }

        // 初始化描边画笔
        strokePaint = new Paint();
        strokePaint.setAntiAlias(true);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(strokeWidth);
        strokePaint.setColor(strokeColor);

        // 设置填充颜色（会覆盖xml中设置的textColor）
        if (isStrokeEnabled) {
            setTextColor(fillColor);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!isStrokeEnabled) {
            super.onDraw(canvas);
            return;
        }

        String text = getText().toString();
        if (text.isEmpty()) {
            super.onDraw(canvas);
            return;
        }

        canvas.save();

        Paint textPaint = getPaint();
        textPaint.setTextSize(getTextSize());
        textPaint.setTypeface(getTypeface());
        textPaint.setAntiAlias(true);

        // 获取文字测量信息
        Paint.FontMetrics fm = textPaint.getFontMetrics();

        // 计算水平居中位置
        float textWidth = textPaint.measureText(text);
        float x = (getWidth() - textWidth) / 2f;

        // 计算垂直居中位置
        // 文字基线Y坐标 = 视图高度的一半 + (ascent + descent) / 2
        float y = getHeight() / 2f - (fm.ascent + fm.descent) / 2f;

        // 1. 绘制描边
        textPaint.setStyle(Paint.Style.STROKE);
        textPaint.setStrokeWidth(strokeWidth);
        textPaint.setColor(strokeColor);
        canvas.drawText(text, x, y, textPaint);

        // 2. 绘制填充
        textPaint.setStyle(Paint.Style.FILL);
        textPaint.setColor(fillColor);
        canvas.drawText(text, x, y, textPaint);

        canvas.restore();
    }

    // 辅助方法：获取基线偏移
    private float getBaselineOffset() {
        Paint.FontMetrics fm = getPaint().getFontMetrics();
        return (fm.ascent + fm.descent) / 2f;
    }


    // ========== 设置方法 ==========

    /**
     * 设置描边宽度
     */
    public void setStrokeWidth(float width) {
        this.strokeWidth = width;
        if (strokePaint != null) {
            strokePaint.setStrokeWidth(width);
        }
        invalidate();
    }

    /**
     * 设置描边颜色
     */
    public void setStrokeColor(int color) {
        this.strokeColor = color;
        if (strokePaint != null) {
            strokePaint.setColor(color);
        }
        invalidate();
    }

    /**
     * 设置填充颜色（实体颜色）
     */
    public void setFillColor(int color) {
        this.fillColor = color;
        setTextColor(color); // 更新TextView的文字颜色
        invalidate();
    }

    /**
     * 设置描边是否启用
     */
    public void setStrokeEnabled(boolean enabled) {
        this.isStrokeEnabled = enabled;
        if (enabled) {
            setTextColor(fillColor);
        } else {
            // 如果禁用描边，恢复原来的文字颜色
            super.setTextColor(fillColor);
        }
        invalidate();
    }

    /**
     * 同时设置所有描边属性
     */
    public void setStrokeAttributes(float width, int strokeColor, int fillColor) {
        this.strokeWidth = width;
        this.strokeColor = strokeColor;
        this.fillColor = fillColor;

        if (strokePaint != null) {
            strokePaint.setStrokeWidth(width);
            strokePaint.setColor(strokeColor);
        }

        setTextColor(fillColor);
        invalidate();
    }

    /**
     * 获取描边宽度
     */
    public float getStrokeWidth() {
        return strokeWidth;
    }

    /**
     * 获取描边颜色
     */
    public int getStrokeColor() {
        return strokeColor;
    }

    /**
     * 获取填充颜色
     */
    public int getFillColor() {
        return fillColor;
    }
}