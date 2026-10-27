package com.sven.cardesk.order;

import android.annotation.SuppressLint;
import android.content.Context;

public class CommonConstants {
    @SuppressLint("StaticFieldLeak")
    public static Context sContext;

    public static final int NEW_STATE_EXIT_APP = 100;
    public static final int NEW_STATE_START_VIDEO = 101;
    public static final int NEW_PARAM_OPEN_CAR_HOME_THEME = 102;
    public static final int NEW_PARAM_UDP_DROP_FRAME = 103;
    public static final int NEW_TOUCH_EVENT_KEY = 104;
    public static final int NEW_TOUCH_EVENT_FINGER = 105;
    public static final int NEW_PARAM_PHONE_PARAM = 106;
    public static final int NEW_PARAM_CAR_INIT_PARAM = 107;
    public static final int NEW_PARAM_SCREEN_CHANGED = 108;
    public static final int NEW_PARAM_VIDEO_SPS_PPS = 109;

    public static final int NEW_CAR_SHOW_VIDEO_SIZE = 110;
    public static final int NEW_PHONE_CAST_DISPLAY_ID = 111;
    public static final int NEW_PARAM_CAR_GET_APP_INFO_LIST = 112;
    public static final int NEW_PARAM_CAR_GET_APP_ICON = 113;

    public static final int NEW_PARAM_PHONE_SYNC_APP_ICON_LIST = 114;

    public static final int NEW_PARAM_CAR_OPEN_APP = 115;
    public static final int NEW_PARAM_PHONE_OPEN_DUO_KAI_THEME = 116;

    public static final int NEW_PARAM_PHONE_CLOSE_APP = 117;

    public static final int NEW_PARAM_DUO_KAI_APP_FLOW = 118;

    public static final int NEW_PARAM_KEY_BOARD_EVENT = 119;

    public static final int NEW_PARAM_KEY_BOARD_SHOW = 120;

    public static final int NEW_PARAM_SCREEN_BRIGHT = 121;

    public static final int NEW_PARAM_AUDIO_SPS_PPS = 122;

    public static final int NEW_PARAM_PHONE_SET_AUDIO_PUSH_STATUS = 123;

    public static final int NEW_PARAM_PHONE_IS_SUPPORT_UDP = 124;

    public static final int NEW_PARAM_CAR_DUO_KAI_APP_LIST_NEED_SYNC = 125;

    public static final int NEW_PARAM_CAR_CAST_WINDOW_TIPS = 126;
    public static final int NEW_PARAM_KEEP_ALIVE = 127;

    public static final int NEW_PARAM_CAR_IME_INPUT = 132;
    public static final int NEW_PARAM_PHONE_WHOLE_CAST_EVENT = 133;
    public static final int NEW_PARAM_PHONE_CONSUME_REWARD_NUM = 134;
    public static final int NEW_PARAM_BlACK_PAGE = 135;
    public static final int NEW_PARAM_BlACK_PAGE_CLICK = 136;
    public static final int NEW_PARAM_SETTING_PARAMS = 137;
    public static final int NEW_PARAM_ROBOT_ORDER_WINDOW_START_OR_STOP = 138;
    public static final int NEW_PARAM_ORDER_ROBOT_AUTO_CLICK = 139;
    public static final int NEW_PARAM_PHONE_WHOLE_ACT_START_SUCCESS = 140;
    public static final int NEW_PARAM_PHONE_TTS_TEXT = 141;
    public static final int NEW_PARAM_ROBOT_ORDER_GET_WINDOW_INFO = 142;

    public static final int NEW_PARAM_ROBOT_ORDER_SPEECH_RECOGNIZE_TEXT = 143;
    public static final int NEW_PARAM_PHONE_OCR_RESULT_TO_REMOTE = 144;

    public static final int NEW_PARAM_PHONE_TTS_AUDIO_FILE_SYNC = 145;
    public static final int NEW_PARAM_TRAFFIC_LIGHT_ACTIVE = 146;
    public static final int NEW_PARAM_TRAFFIC_LIGHT_ACTIVE_RESULT = 147;

    public static final int NEW_PARAM_COMMON_SWITCH_STATUS_ONLY_ADB_SERVER = 148;
    public static final int NEW_PARAM_COMMON_SWITCH_STATUS = 149;
    public static final int NEW_ADB_SERVER_LOCAL_PHONE_TRANS = 1000;
    public static final int NEW_ADB_SERVER_LOCAL_FOR_OPEN_OR_CLOSE_APP = 1002;
    public static final int NEW_ADB_SERVER_LOCAL_FOR_BlACK_PAGE = 1003;
    public static final int NEW_ADB_SERVER_LOCAL_FOR_COMMON_CONFIG = 1004;

    public static final int NEW_ADB_SERVER_LOCAL_FOR_OPEN_APP = 1005;
    public static final int NEW_ADB_SERVER_LOCAL_FOR_CLOSE_APP = 1006;

    public static final int NEW_ADB_SERVER_LOCAL_FOR_SPEECH_RECOGNITION = 1007;

    public static final String ACTION_REMOTE_ADB_COMMON_SYNC_DATA = "ACTION_REMOTE_ADB_COMMON_SYNC_DATA";


    public static final int NEW_PARAM_PHONE_CAR_ACTION_TYPE = 111111;

    // -------------------------------------------------------------------------------------------------


    public static final int ORDER_ROBOT_FROM_TYPE_SCREEN_OCR = 0;
    public static final int ORDER_ROBOT_FROM_TYPE_ACCESSIBILITY = 1;
    public static final int ORDER_ROBOT_TYPE_PHONE_NUMBER = 1;
    public static final int ORDER_ROBOT_TYPE_CAR_ARRIVE_END_POS = 2;
    // 接到了新的订单
    public static final int ORDER_ROBOT_TYPE_START_NEW_ORDER = 3;
    // 出车中
    public static final int ORDER_ROBOT_TYPE_LISTENING_ORDER = 4;
    // 收车中
    public static final int ORDER_ROBOT_TYPE_NEED_START_LISTEN_ORDER = 5;
    // 二次确认收车
    public static final int ORDER_ROBOT_TYPE_CHECK_AGAIN = 6;
    public static final int ORDER_ROBOT_TYPE_CAR_ORDER_CONFIRM = 7;
    public static final int ORDER_ROBOT_TYPE_IME_INPUT_SHOW = 99;
    public static final int ORDER_ROBOT_TYPE_IME_INPUT_HIDE = 98;


    public static final String CAST_MAIN_WINDOW_UUID = "com.sven.mainCast";
    public static final String DEFAULT_APP_PACKAGE_NAME = "com.sven.mycar";
    public static final String APP_PACKAGE_NAME = "com.sven.mycar";

    public static final byte PACKET_PREFIX_COMM_PARAM = 1;
    public static final byte PACKET_PREFIX_VIDEO_FRAME = 2;
    public static final byte PACKET_PREFIX_AUDIO_FRAME = 3;
    public final static byte BYTE_KEY_FRAME_FLAG = 1;
    public final static byte BYTE_KEY_NORMAL_FLAG = 0;


    public static final int VIDEO_DATA_COMMON_PRE_HEADER_LEN = 18;
    public static final int VIDEO_DATA_UDP_DATA_HEADER_LEN = 26;

    public static final int UDP_PORT_FOR_VIDEO_SENDER = 10245;
    public static final int UDP_PORT_FOR_AUDIO_SENDER_FOR_PHONE = 10246;
    public static final int REMOTE_ADB_SERVER_WEBSOCKET_PORT = 11248;
    public static final int REMOTE_LOCAL_PHONE_SERVER_WEBSOCKET_PORT = 11250;
    public static final int PHONE_ADB_SERVER_UDP_PORT = 11251;


    public static final int PHONE_CLICK_EVENT_HOME = 3;
    public static final int PHONE_CLICK_EVENT_BACK = 4;
    public static final int PHONE_CLICK_EVENT_SWITCH_APP = 187;


    public static final String MESSAGE_ALREADY_ATTACHED_CLIENT = "client_attached";
    public static final String BINDER_DESCRIPTOR = "com.sven.adbserver.IMyAdbService";
    public static final String PHONE_WHOLE_WINDOW_NAME_END = "_phone_whole";
    public static final String PHONE_WHOLE_ROOT_WINDOW_PACKAGE_NAME = "com.sven.root_window_phone_whole";
    public static final int PHONE_WHOLE_ROOT_WINDOW_UUID = -1;


    public static final int VIDEO_TRANS_TYPE_UDP = 4;
    public static long lastSendDataTime = 0L;


    public static final int UDP_MTU = 1400;


    // -----------------------------------------车机端语音播报类型--------------------------------------------------------
    public static final String CAR_TTS_TYPE_AUDIO_ROBOT_ORDER_NEW_ORDER_CLOSE = "0";
    public static final String CAR_TTS_TYPE_AUDIO_ROBOT_ORDER_NEW_ORDER = "1";
    public static final String CAR_TTS_TYPE_AUDIO_ROBOT_ORDER_OFFLINE_ERROR = "2";
    public static final String CAR_TTS_TYPE_AUDIO_ROBOT_ORDER_ONLINE_ERROR = "3";
    public static final String CAR_TTS_TYPE_AUDIO_ROBOT_ORDER_PHONE_NUM = "phone_num";
    public static final String CAR_TTS_TYPE_AUDIO_ROBOT_ORDER_ARRIVE_START_POS = "arrive_start_pos";
    public static final String CAR_TTS_TYPE_AUDIO_ROBOT_ORDER_ARRIVE_END_POS = "arrive_end_pos";
    public static final String CAR_TTS_TYPE_AUDIO_TRAFFIC_GUIDE_SLOW = "traffic_guide_slow";
    public static final String CAR_TTS_TYPE_AUDIO_TRAFFIC_GUIDE_SLOW_LEFT = "traffic_guide_slow_left";
    public static final String CAR_TTS_TYPE_AUDIO_TRAFFIC_GUIDE_SLOW_FRONT = "traffic_guide_slow_front";
    public static final String CAR_TTS_TYPE_AUDIO_TRAFFIC_GUIDE_GO = "traffic_guide_go";
    public static final String CAR_TTS_TYPE_AUDIO_TRAFFIC_GUIDE_GO_LEFT = "traffic_guide_go_left";
    public static final String CAR_TTS_TYPE_AUDIO_TRAFFIC_GUIDE_GO_FRONT = "traffic_guide_go_front";
    public static final String CAR_TTS_TYPE_AUDIO_TRAFFIC_GUIDE_RIGHT_RED = "traffic_guide_right_red";
    public static final String CAR_TTS_TYPE_AUDIO_TRAFFIC_GUIDE_RIGHT_RED_LEFT = "traffic_guide_right_red_left";
    public static final String CAR_TTS_TYPE_AUDIO_TRAFFIC_GUIDE_RIGHT_RED_FRONT = "traffic_guide_right_red_front";


}
