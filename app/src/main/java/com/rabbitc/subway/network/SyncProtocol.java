package com.rabbitc.subway.network;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 设备同步的二进制协议（与 MetroEditor 的 TcpSyncServer.cs 一致，全部小端序）。
 *
 * <p>帧格式：{@code [4 bytes payload_length][payload]}，payload 首字节为消息类型：</p>
 * <pre>
 * 0x01 Hello          客户端→服务端  [类型][2字节设备名长度][设备名]
 * 0x02 Welcome        服务端→客户端  [类型][2字节服务端名长度][服务端名]
 * 0x03 SyncData       服务端→客户端  [类型][2字节文件名长度][文件名][4字节数据长度][数据]
 * 0x04 SyncResult     客户端→服务端  [类型][1字节成功][2字节消息长度][消息]
 * 0x05/0x06 Ping/Pong 双向
 * 0x07 Disconnect     双向
 * 0x08 RequestRecords 请求方→持有方  [类型][1字节记录类型]
 * 0x09 RecordsData    持有方→请求方  [类型][1字节记录类型][4字节 JSON 长度][JSON]
 * 0x0A PushRecords    推送方→接收方  [类型][1字节记录类型][4字节 JSON 长度][JSON]
 * 0x0B RecordsResult  接收方→推送方  [类型][1字节记录类型][1字节成功][2字节消息长度][消息]
 * </pre>
 *
 * <p>记录类型：1 = 站点打卡，2 = 历史行程，3 = 投递记录，4 = 求职配置，5 = 简历主稿。</p>
 *
 * <p>手机与手机互传时两边角色是对称的：一端开监听当「接收端」，
 * 另一端用 {@link TcpSyncClient} 连过去，协议帧完全一样。</p>
 */
public final class SyncProtocol {

    // ======================== 消息类型 ========================
    public static final byte MSG_HELLO = 0x01;
    public static final byte MSG_WELCOME = 0x02;
    public static final byte MSG_SYNC_DATA = 0x03;
    public static final byte MSG_SYNC_RESULT = 0x04;
    public static final byte MSG_PING = 0x05;
    public static final byte MSG_PONG = 0x06;
    public static final byte MSG_DISCONNECT = 0x07;
    public static final byte MSG_REQUEST_RECORDS = 0x08;
    public static final byte MSG_RECORDS_DATA = 0x09;
    public static final byte MSG_PUSH_RECORDS = 0x0A;
    public static final byte MSG_RECORDS_RESULT = 0x0B;

    // ======================== 记录类型 ========================
    public static final byte RECORD_CHECKIN = 1;
    public static final byte RECORD_TRIP = 2;
    /** 求职助手的投递记录（JdRecord 全量）。 */
    public static final byte RECORD_JD_RECORDS = 3;
    /** 求职助手配置：个人信息 / AI 端点 / 评分口径 / 解析规则 / 招呼语模板。 */
    public static final byte RECORD_JD_CONFIG = 4;
    /** 简历主稿（resume_main.md）。 */
    public static final byte RECORD_JD_RESUME = 5;

    /** 一次连接里要互换的全部记录类型，顺序即收发顺序。 */
    public static final byte[] ALL_RECORD_TYPES = {
            RECORD_CHECKIN, RECORD_TRIP, RECORD_JD_RECORDS, RECORD_JD_CONFIG, RECORD_JD_RESUME
    };

    /** 默认监听端口，与电脑端、手动连接对话框的默认值保持一致。 */
    public static final int DEFAULT_PORT = 28080;
    /** UDP 设备发现端口。 */
    public static final int UDP_DISCOVERY_PORT = 28081;

    /** 单帧上限，防止对端发个畸形长度把内存吃光。 */
    private static final int MAX_FRAME = 100 * 1024 * 1024;

    /**
     * 创建 SyncProtocol 实例，初始化内部状态。
     */
    private SyncProtocol() {
    }

    // ======================== 帧编解码 ========================

    /** 读一帧，返回 payload（含类型字节）；连接断开返回 null。 */
    public static byte[] readFrame(DataInputStream in) throws IOException {
        byte[] len = new byte[4];
        if (!readExact(in, len, 4)) return null;
        int length = (len[0] & 0xFF)
                | ((len[1] & 0xFF) << 8)
                | ((len[2] & 0xFF) << 16)
                | ((len[3] & 0xFF) << 24);
        if (length <= 0 || length > MAX_FRAME) return null;
        byte[] payload = new byte[length];
        if (!readExact(in, payload, length)) return null;
        return payload;
    }

    /**
     * 读取exact。
     *
     * @param in 在 参数
     * @param buffer buffer 参数
     * @param count 统计 参数
     * @return 是否满足条件
     */
    private static boolean readExact(InputStream in, byte[] buffer, int count) throws IOException {
        int offset = 0;
        while (offset < count) {
            int read = in.read(buffer, offset, count - offset);
            if (read == -1) return false;
            offset += read;
        }
        return true;
    }

    /** 写一帧。 */
    public static void writeFrame(DataOutputStream out, byte[] payload) throws IOException {
        int length = payload.length;
        out.writeByte(length & 0xFF);
        out.writeByte((length >> 8) & 0xFF);
        out.writeByte((length >> 16) & 0xFF);
        out.writeByte((length >> 24) & 0xFF);
        out.write(payload);
        out.flush();
    }

    // ======================== 组包 ========================

    /** [0x02][2字节名字长度][名字] */
    public static byte[] welcome(String name) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[1 + 2 + bytes.length];
        payload[0] = MSG_WELCOME;
        putShort(payload, 1, bytes.length);
        System.arraycopy(bytes, 0, payload, 3, bytes.length);
        return payload;
    }

    /** [0x08][记录类型] */
    public static byte[] requestRecords(byte recordType) {
        return new byte[]{MSG_REQUEST_RECORDS, recordType};
    }

    /** [0x0A][记录类型][4字节长度][JSON] */
    public static byte[] pushRecords(byte recordType, String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[1 + 1 + 4 + bytes.length];
        payload[0] = MSG_PUSH_RECORDS;
        payload[1] = recordType;
        putInt(payload, 2, bytes.length);
        System.arraycopy(bytes, 0, payload, 6, bytes.length);
        return payload;
    }

    /** [0x0B][记录类型][1字节成功][2字节消息长度][消息] */
    public static byte[] recordsResult(byte recordType, boolean success, String message) {
        byte[] bytes = (message == null ? "" : message).getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[1 + 1 + 1 + 2 + bytes.length];
        payload[0] = MSG_RECORDS_RESULT;
        payload[1] = recordType;
        payload[2] = (byte) (success ? 1 : 0);
        putShort(payload, 3, bytes.length);
        System.arraycopy(bytes, 0, payload, 5, bytes.length);
        return payload;
    }

    // ======================== 读字段 ========================

    /**
     * 读取shortstring。
     *
     * @param body body 参数
     * @param offset offset 参数
     * @return 结果字符串
     */
    public static String readShortString(byte[] body, int offset) {
        if (body == null || body.length < offset + 2) return "";
        int len = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
        int start = offset + 2;
        if (len <= 0 || body.length < start + len) return "";
        return new String(body, start, len, StandardCharsets.UTF_8);
    }

    /** 从 offset 读 4 字节小端 int，越界返回 -1。 */
    public static int readInt(byte[] body, int offset) {
        if (body == null || body.length < offset + 4) return -1;
        return (body[offset] & 0xFF)
                | ((body[offset + 1] & 0xFF) << 8)
                | ((body[offset + 2] & 0xFF) << 16)
                | ((body[offset + 3] & 0xFF) << 24);
    }

    /** 从 offset 读「4字节长度 + UTF-8」，用于 RECORDS_DATA / PUSH_RECORDS。 */
    public static String readSizedString(byte[] body, int offset) {
        int len = readInt(body, offset);
        int start = offset + 4;
        if (len < 0 || body.length < start + len) return null;
        return new String(body, start, len, StandardCharsets.UTF_8);
    }

    /**
     * 写入short。
     *
     * @param target 目标
     * @param offset offset 参数
     * @param value 值
     */
    private static void putShort(byte[] target, int offset, int value) {
        target[offset] = (byte) (value & 0xFF);
        target[offset + 1] = (byte) ((value >> 8) & 0xFF);
    }

    /**
     * 写入int。
     *
     * @param target 目标
     * @param offset offset 参数
     * @param value 值
     */
    private static void putInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value & 0xFF);
        target[offset + 1] = (byte) ((value >> 8) & 0xFF);
        target[offset + 2] = (byte) ((value >> 16) & 0xFF);
        target[offset + 3] = (byte) ((value >> 24) & 0xFF);
    }

}
