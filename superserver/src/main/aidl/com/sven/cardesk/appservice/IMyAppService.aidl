package com.sven.cardesk.appservice;

/**
 * MySuperServer 访问 APP 进程的接口。
 *
 * <p>目前只保留一个统一的消息通道：服务端把事件序列化成 jsonStr，
 * APP 自行解析并分发到对应窗口。</p>
 */
interface IMyAppService {

    /**
     * 服务端 -> APP 的消息通道。
     *
     * <p>示例：窗口应用被系统强制休眠</p>
     * <pre>
     * {"type":"window_app_sleep","packageName":"com.xxx","displayId":12}
     * </pre>
     */
    oneway void sendMsg(in String jsonStr);
}
