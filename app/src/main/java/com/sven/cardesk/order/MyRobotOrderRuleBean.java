package com.sven.cardesk.order;


import com.sven.cardesk.data.BaseBean;

import java.util.ArrayList;
import java.util.Arrays;

public class MyRobotOrderRuleBean extends BaseBean {

    public int type;
    public ArrayList<String> ruleTexts;


    public MyRobotOrderRuleBean(int type, ArrayList<String> ruleTexts) {
        this.type = type;
        this.ruleTexts = ruleTexts;
    }

    @Override
    public String toString() {
        return "MyRobotOrderBean{" +
                "type=" + type +
                ", ruleTexts=" + ruleTexts +
                '}';
    }


    private static final ArrayList<MyRobotOrderRuleBean> myRobotOrderRules = new ArrayList<>();

    public static ArrayList<MyRobotOrderRuleBean> getRuleDataList(MyCarConfigBean myCarConfigBean) {
        if (!myRobotOrderRules.isEmpty()) {
            return myRobotOrderRules;
        }
        ArrayList<MyRobotOrderRuleBean> initDataList = MyRobotOrderRuleBean.getInitDataList();
        if (myCarConfigBean == null || myCarConfigBean.getRobotOrderRules() == null) {
            return initDataList;
        }
        myRobotOrderRules.addAll(initDataList);
        ArrayList<MyRobotOrderRuleBean> configRuleList = myCarConfigBean.getRobotOrderRules();
        for (MyRobotOrderRuleBean item : myRobotOrderRules) {
            ArrayList<String> ruleTexts = item.ruleTexts;
            for (MyRobotOrderRuleBean configRule : configRuleList) {
                if (configRule.type == item.type) {
                    for (String configRuleText : configRule.ruleTexts) {
                        if (!ruleTexts.contains(configRuleText)) {
                            ruleTexts.add(configRuleText);
                        }
                    }
                }
            }
        }
        return myRobotOrderRules;
    }


    public static ArrayList<MyRobotOrderRuleBean> getInitDataList() {
        return new ArrayList<>(
                Arrays.asList(
                        new MyRobotOrderRuleBean(1,
                                new ArrayList<>(Arrays.asList(
                                        "输入乘客手机",
                                        "尾号验证",
                                        "手机尾号后",
                                        "手机号后四位",
                                        "手机号验证"
                                ))
                        ),
                        new MyRobotOrderRuleBean(2,
                                new ArrayList<>(Arrays.asList(
                                        "到达目的地",
                                        "到达乘客终点",
                                        "到达约定终点",
                                        "到达下车点",
                                        "到达下车",
                                        "行程结束",
                                        "结束行程",
                                        "完成行程",
                                        "行程完成",
                                        "服务完成",
                                        "完成服务",
                                        "结束服务",
                                        "已到达",
                                        "服务结束"
                                ))
                        ),
                        new MyRobotOrderRuleBean(3,
                                new ArrayList<>(Arrays.asList(
                                        "去接客户",
                                        "去接乘客",
                                        "接到乘客",
                                        "到达乘客起点",
                                        "到达约定地点",
                                        "到达上车地点",
                                        "到达上车起点",
                                        "到达上车点",
                                        "到达上车",
                                        "出发",
                                        "乘客已上车",
                                        "行程开始",
                                        "开始行程",
                                        "服务开始",
                                        "开始服务"
                                ))
                        ),
                        new MyRobotOrderRuleBean(4,
                                new ArrayList<>(Arrays.asList(
                                        "听单中点击可下线",
                                        "收车",
                                        "下线",
                                        "休息"
                                ))
                        ),
                        new MyRobotOrderRuleBean(5,
                                new ArrayList<>(Arrays.asList(
                                        "滑动出车",
                                        "立即出车",
                                        "点击接单",
                                        "开始接单",
                                        "上线接单",
                                        "上线",
                                        "出车"
                                ))
                        )
                )

        );
    }
}