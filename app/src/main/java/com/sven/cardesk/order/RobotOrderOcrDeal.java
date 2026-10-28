package com.sven.cardesk.order;

import android.graphics.Rect;

import com.sven.cardesk.core.base.CommonLogUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * 从 CarPhoneExtention 的 {@code PhoneRobotOrderHelper.dealWithOcrText} 忠实移植而来。
 *
 * <p>使用共享的 {@link MyRobotOrderRuleBean} 规则和 {@link MyRobotOrderHelper#isKeywordsInOrder}，
 * 将订单页面的 OCR 文本行归类为 {@link MyRobotOrderBean}。</p>
 */
public class RobotOrderOcrDeal {

    public static void dealWithOcrText(RobotOrderOcrBean robotOrderOcrBean,
                                       MyRobotOrderBean myRobotOrderBean,
                                       int widthBitmap,
                                       int heightBitmap,
                                       List<NodeTextLineInfo> linTextList,
                                       ArrayList<MyRobotOrderRuleBean> myRobotOrderRuleBeans) {
        int fromType = robotOrderOcrBean.getFromType();
        CommonLogUtils.i("RobotOrderOcrDeal 开始 OCR 文本分类，fromType=" + fromType
                + ";文本行数=" + (linTextList == null ? 0 : linTextList.size()));
        int videoPushWidth = robotOrderOcrBean.getVideoPushWidth();
        int videoPushHeight = robotOrderOcrBean.getVideoPushHeight();
        float captureHeightScale = robotOrderOcrBean.getCaptureHeightScale();
        float capturePosYScale = robotOrderOcrBean.getCapturePosYScale();
        String taxiPackageName = robotOrderOcrBean.getTaxiPackageName();
        int expectRobotOrderType = robotOrderOcrBean.getExpectRobotOrderType();
        if (robotOrderOcrBean.isWholePage()) {
            capturePosYScale = 0.0f;
        }

        if (MyRobotOrderBean.isCapturePhoneNum(fromType)) {
            // 获取手机尾号
            for (NodeTextLineInfo mergedLine : linTextList) {
                String lineText = mergedLine.lineText;
                Rect lineMaxRect = new Rect();
                for (NodeTextInfo line : mergedLine.list) {
                    if (line.rect.height() > lineMaxRect.height()) {
                        lineMaxRect = line.rect;
                    }
                }

                if (lineMaxRect.height() == 0) {
                    continue;
                }
                for (NodeTextInfo line : mergedLine.list) {
                    String textStr = line.text;
                    Rect boundingBox = line.rect;
                    float confidence = line.score;
                    if (confidence < 0.4f) {
                        continue;
                    }
                    CommonLogUtils.i("PhoneRobotOrderHelper dealWithOcrText phoneNum line textStr=" + textStr
                            + ";boundingBox=" + boundingBox
                            + ";confidence=" + confidence);
                    if (myRobotOrderBean.type < 0) {
                        for (MyRobotOrderRuleBean robotOrderRuleBean : myRobotOrderRuleBeans) {
                            if (robotOrderRuleBean.type == CommonConstants.ORDER_ROBOT_TYPE_PHONE_NUMBER) {
                                for (String ruleText : robotOrderRuleBean.ruleTexts) {
                                    if (MyRobotOrderHelper.isKeywordsInOrder(textStr, ruleText)) {
                                        myRobotOrderBean.type = robotOrderRuleBean.type;
                                        myRobotOrderBean.mainTextRect = scaledRect(
                                                boundingBox, widthBitmap, heightBitmap,
                                                videoPushWidth, videoPushHeight);
                                        myRobotOrderBean.mainTextStr = textStr;
                                    }
                                }
                                break;
                            }
                        }
                    }
                }
                if (myRobotOrderBean.type > 0) {
                    if (lineText.contains("位")) {
                        if (lineText.contains("前")) {
                            myRobotOrderBean.robotTipStr = "-1";
                            return;
                        } else if (lineText.contains("后")) {
                            myRobotOrderBean.robotTipStr = "-2";
                            return;
                        }
                    }
                }
            }
        } else if (MyRobotOrderBean.isAgainCheck(fromType)) {
            for (NodeTextLineInfo mergedLine : linTextList) {
                Rect lineMaxRect = new Rect();
                for (NodeTextInfo line : mergedLine.list) {
                    if (line.rect.height() > lineMaxRect.height()) {
                        lineMaxRect = line.rect;
                    }
                }
                if (lineMaxRect.height() == 0) {
                    continue;
                }
                if (lineMaxRect.centerY() < heightBitmap * 0.5f) {
                    continue;
                }
                // 二次确认收车或者出车；
                for (NodeTextInfo line : mergedLine.list) {
                    String textStr = line.text.replaceAll("[^\\u4E00-\\u9FA5]", "");
                    Rect boundingBox = line.rect;
                    float confidence = line.score;
                    CommonLogUtils.i("PhoneRobotOrderHelper dealWithOcrText isAgainCheck line textStr=" + textStr
                            + ";boundingBox=" + boundingBox
                            + ";confidence=" + confidence);
                    if (confidence < 0.05f) {
                        continue;
                    }
                    if (expectRobotOrderType == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                        // 二次确认收车情况
                        for (MyRobotOrderRuleBean robotOrderRuleBean : myRobotOrderRuleBeans) {
                            if (robotOrderRuleBean.type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                                for (String ruleText : robotOrderRuleBean.ruleTexts) {
                                    if (MyRobotOrderHelper.isKeywordsInOrder(textStr, ruleText)
                                            && ((textStr.length() - ruleText.length()) <= 3
                                            || MyRobotOrderHelper.isKeywordsInOrder(textStr, "自动" + ruleText)
                                            || MyRobotOrderHelper.isKeywordsInOrder(textStr, "继续" + ruleText)
                                            || MyRobotOrderHelper.isKeywordsInOrder(textStr, "仍要" + ruleText)
                                            || MyRobotOrderHelper.isKeywordsInOrder(textStr, "确认" + ruleText)
                                            || MyRobotOrderHelper.isKeywordsInOrder(textStr, "确定" + ruleText))
                                            && !textStr.contains("收车费")
                                    ) {
                                        myRobotOrderBean.type = robotOrderRuleBean.type;
                                        myRobotOrderBean.mainTextRect = scaledRect(
                                                boundingBox, widthBitmap, heightBitmap,
                                                videoPushWidth, videoPushHeight);
                                        myRobotOrderBean.mainTextStr = textStr;
                                        return;
                                    }
                                }
                                break;
                            }
                        }

                        if (taxiPackageName.startsWith("com.szzc.ucar.ptdriver")) {
                            // 神州出行APP，单独处理，统一的状态切换按钮；小弹窗点击 临时小休 按钮 才是真的收车；
                            if (MyRobotOrderHelper.isKeywordsInOrder(textStr, "临时小休")) {
                                myRobotOrderBean.type = CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER;
                                myRobotOrderBean.mainTextRect = scaledRect(
                                        boundingBox, widthBitmap, heightBitmap,
                                        videoPushWidth, videoPushHeight);
                                myRobotOrderBean.mainTextStr = textStr;
                                return;
                            }
                        }
                    } else if (expectRobotOrderType == CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER) {
                        // 二次确认出车情况
                        if (taxiPackageName.startsWith("com.szzc.ucar.ptdriver")) {
                            // 神州出行APP，单独处理，统一的状态切换按钮；小弹窗点击 我要上线 按钮 才是真的出车；
                            if (MyRobotOrderHelper.isKeywordsInOrder(textStr, "我要上线")) {
                                myRobotOrderBean.type = CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER;
                                myRobotOrderBean.mainTextRect = scaledRect(
                                        boundingBox, widthBitmap, heightBitmap,
                                        videoPushWidth, videoPushHeight);
                                myRobotOrderBean.mainTextStr = textStr;
                                return;
                            }
                        }
                    }
                }
            }
        } else {
            // 获取底部行程状态
            for (NodeTextLineInfo mergedLine : linTextList) {
                Rect lineMaxRect = new Rect();
                for (NodeTextInfo line : mergedLine.list) {
                    if (line.rect.height() > lineMaxRect.height()) {
                        lineMaxRect = line.rect;
                    }
                }
                if (lineMaxRect.height() == 0) {
                    continue;
                }
                for (NodeTextInfo line : mergedLine.list) {
                    String textStr = line.text.replaceAll("[^\\u4E00-\\u9FA5]", "");
                    Rect boundingBox = line.rect;
                    float confidence = line.score;
                    CommonLogUtils.i("PhoneRobotOrderHelper dealWithOcrText bottom line textStr=" + textStr
                            + ";boundingBox=" + boundingBox
                            + ";confidence=" + confidence);
                    if (confidence < 0.05f) {
                        continue;
                    }
                    if (checkIsSpecialApp(myRobotOrderBean, robotOrderOcrBean, textStr, boundingBox,
                            widthBitmap, heightBitmap)) {
                        if (myRobotOrderBean.type > 0) {
                            return;
                        }
                        continue;
                    }
                    for (MyRobotOrderRuleBean robotOrderRuleBean : myRobotOrderRuleBeans) {
                        for (String ruleText : robotOrderRuleBean.ruleTexts) {
                            if (MyRobotOrderHelper.isKeywordsInOrder(textStr, ruleText)
                                    && (textStr.length() - ruleText.length()) <= 3
                                    && !textStr.contains("收车费")
                            ) {
                                Rect mainTextRect = new Rect(
                                        (int) (boundingBox.left * 1f / widthBitmap * videoPushWidth),
                                        (int) ((lineMaxRect.top * 1f / heightBitmap * captureHeightScale + capturePosYScale) * videoPushHeight),
                                        (int) (boundingBox.right * 1f / widthBitmap * videoPushWidth),
                                        (int) ((lineMaxRect.bottom * 1f / heightBitmap * captureHeightScale + capturePosYScale) * videoPushHeight)
                                );
                                myRobotOrderBean.type = robotOrderRuleBean.type;
                                myRobotOrderBean.mainTextRect = mainTextRect;
                                myRobotOrderBean.mainTextStr = textStr;

                                if (myRobotOrderBean.type == CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER) {
                                    // 听单中；重新计算；缩小范围，减少因为雷达动画引发的检测影响；
                                    if (mainTextRect.width() > 0 && mainTextRect.height() > 0) {
                                        int height1 = mainTextRect.height();
                                        int width1 = mainTextRect.width();
                                        int minSize = Math.min(height1, width1);
                                        myRobotOrderBean.mainTextRect = new Rect(
                                                (int) (mainTextRect.right - minSize * 0.7f),
                                                mainTextRect.top,
                                                mainTextRect.right,
                                                mainTextRect.bottom
                                        );
                                    }
                                }
                                return;
                            }
                        }
                    }
                }
                if (myRobotOrderBean.type < 0) {
                    for (NodeTextInfo line : mergedLine.list) {
                        String textStr = line.text;
                        Rect boundingBox = line.rect;
                        float confidence = line.score;
                        if (confidence < 0.05f) {
                            continue;
                        }
                        if (textStr.startsWith("到达")) {
                            // 通用匹配；适配一些小平台，文案不规则；包含达到，并且在页面中间；
                            Rect mainTextRect = new Rect(
                                    (int) (boundingBox.left * 1f / widthBitmap * videoPushWidth),
                                    (int) ((lineMaxRect.top * 1f / heightBitmap * captureHeightScale + capturePosYScale) * videoPushHeight),
                                    (int) (boundingBox.right * 1f / widthBitmap * videoPushWidth),
                                    (int) ((lineMaxRect.bottom * 1f / heightBitmap * captureHeightScale + capturePosYScale) * videoPushHeight)
                            );
                            if (myRobotOrderBean.mainTextRect.height() > heightBitmap * 0.8f) {
                                myRobotOrderBean.type = CommonConstants.ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS;
                                myRobotOrderBean.mainTextRect = mainTextRect;
                                myRobotOrderBean.mainTextStr = textStr;
                                return;
                            }
                        }
                    }
                }
            }

            if (taxiPackageName.startsWith("com.sdu.didi.gsui")) {
                // 滴滴出行
                for (NodeTextLineInfo mergedLine : linTextList) {
                    myRobotOrderBean.mainTextStr += mergedLine.lineText;
                }
            }
        }
    }

    private static Rect scaledRect(Rect boundingBox, int widthBitmap, int heightBitmap,
                                   int videoPushWidth, int videoPushHeight) {
        return new Rect(
                (int) (boundingBox.left * 1f / widthBitmap * videoPushWidth),
                (int) (boundingBox.top * 1f / heightBitmap * videoPushHeight),
                (int) (boundingBox.right * 1f / widthBitmap * videoPushWidth),
                (int) (boundingBox.bottom * 1f / heightBitmap * videoPushHeight)
        );
    }

    private static boolean checkIsSpecialApp(MyRobotOrderBean myRobotOrderBean,
                                             RobotOrderOcrBean robotOrderOcrBean,
                                             String textStr,
                                             Rect boundingBox,
                                             int widthBitmap,
                                             int heightBitmap) {
        String taxiPackageName = myRobotOrderBean.taxiPackageName;
        int videoPushWidth = robotOrderOcrBean.getVideoPushWidth();
        int videoPushHeight = robotOrderOcrBean.getVideoPushHeight();
        float captureHeightScale = robotOrderOcrBean.getCaptureHeightScale();
        float capturePosYScale = robotOrderOcrBean.getCapturePosYScale();
        if (robotOrderOcrBean.isWholePage()) {
            capturePosYScale = 0.0f;
        }

        if (taxiPackageName.startsWith("com.szzc.ucar.ptdriver")) {
            // 神州出行；单独适配；
            if (textStr.contains("接单中") || textStr.contains("休息中")) {
                if (textStr.contains("接单中")) {
                    myRobotOrderBean.type = CommonConstants.ORDER_ROBOT_TYPE_LISTENING_ORDER;
                } else {
                    myRobotOrderBean.type = CommonConstants.ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER;
                }
                Rect mainTextRect = new Rect(
                        (int) (boundingBox.left * 1f / widthBitmap * videoPushWidth),
                        (int) ((boundingBox.top * 1f / heightBitmap * captureHeightScale + capturePosYScale) * videoPushHeight),
                        (int) (boundingBox.right * 1f / widthBitmap * videoPushWidth),
                        (int) ((boundingBox.bottom * 1f / heightBitmap * captureHeightScale + capturePosYScale) * videoPushHeight)
                );
                // 默认是右边点击（状态切换按钮）
                myRobotOrderBean.mainTextRect = new Rect(
                        (int) (0.88F * videoPushWidth),
                        mainTextRect.top,
                        (int) (0.94F * videoPushWidth),
                        mainTextRect.bottom
                );
                myRobotOrderBean.mainTextStr = textStr;
                return true;
            }
        }
        return false;
    }
}