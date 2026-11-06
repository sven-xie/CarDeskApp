package com.sven.cardesk.adb;


import android.util.Log;

import java.io.IOException;
import java.io.InputStream;

/**
 * Created by xudong on 2/25/14.
 */
public class Push {

    private AdbConnection adbConnection;
    private InputStream inputStream;
    private String remotePath;

    public Push(AdbConnection adbConnection, InputStream inputStream, String remotePath) {
        this.adbConnection = adbConnection;
        this.inputStream = inputStream;
        this.remotePath = remotePath;
    }

    public void execute() throws InterruptedException, IOException {
        AdbStream stream = adbConnection.open("sync:");

        String sendId = "SEND";

        String mode = ",33206";

        int length = (remotePath + mode).length();

        stream.write(ByteUtils.concat(sendId.getBytes(), ByteUtils.intToByteArray(length)));

        stream.write(remotePath.getBytes());

        stream.write(mode.getBytes());

        byte[] buff = new byte[adbConnection.getMaxData() - 10];

        InputStream is = inputStream;

        long sent = 0;
        long total = inputStream.available();
        double lastProgress = 0;
        while (true) {
            int read = is.read(buff);
            if (read < 0) {
                break;
            }

            stream.write(ByteUtils.concat("DATA".getBytes(), ByteUtils.intToByteArray(read)));

            if (read == buff.length) {
                stream.write(buff);
            } else {
                byte[] tmp = new byte[read];
                System.arraycopy(buff, 0, tmp, 0, read);
                stream.write(tmp);
            }

            sent += read;

            final double progress = (double) (sent * 100 / total);
            if (lastProgress != progress) {
                lastProgress = progress;
                Log.i("AdbPush", "progress->" + lastProgress);
            }

        }

        stream.write(ByteUtils.concat("DONE".getBytes(), ByteUtils.intToByteArray((int) System.currentTimeMillis())));

        byte[] res = stream.read();
        Log.i("AdbPush", "Push result=" + new String(res));
        stream.write(ByteUtils.concat("QUIT".getBytes(), ByteUtils.intToByteArray(0)));
    }
}
