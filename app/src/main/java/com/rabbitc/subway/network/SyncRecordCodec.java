package com.rabbitc.subway.network;

import android.content.Context;

import com.rabbitc.subway.jd.JdSync;
import com.rabbitc.subway.utils.CheckInManager;
import com.rabbitc.subway.utils.TripHistoryManager;

/**
 * 记录类型到具体仓库的映射 —— 服务端和客户端都走这里，避免两边各写一套 switch 走偏。
 *
 * <p>五类记录：打卡、行程、投递记录、求职配置、简历主稿。前两类是 MetroAndroid 原有的，
 * 后三类来自求职助手（见 {@link JdSync}）。</p>
 */
public final class SyncRecordCodec {

    /** 一次导出/合并的结果。 */
    public static final class Result {
        public final boolean ok;
        public final String message;

        Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }

        /**
         * fail。
         *
         * @param message 消息
         * @return Result 实例
         */
        static Result fail(String message) {
            return new Result(false, message);
        }
    }

    /**
     * 创建 SyncRecordCodec 实例，初始化内部状态。
     */
    private SyncRecordCodec() {
    }

    /** 记录类型的中文名，日志与结果提示都用它。 */
    public static String name(byte recordType) {
        switch (recordType) {
            case SyncProtocol.RECORD_CHECKIN:
                return "打卡记录";
            case SyncProtocol.RECORD_TRIP:
                return "行程记录";
            case SyncProtocol.RECORD_JD_RECORDS:
                return "投递记录";
            case SyncProtocol.RECORD_JD_CONFIG:
                return "求职配置";
            case SyncProtocol.RECORD_JD_RESUME:
                return "简历主稿";
            default:
                return "未知记录(" + recordType + ")";
        }
    }

    /** 导出本机某一类记录为 JSON 文本；未知类型返回空串。 */
    public static String export(Context context, byte recordType) {
        switch (recordType) {
            case SyncProtocol.RECORD_CHECKIN:
                return new CheckInManager(context).exportAsJson();
            case SyncProtocol.RECORD_TRIP:
                return new TripHistoryManager(context).exportAsJson();
            case SyncProtocol.RECORD_JD_RECORDS:
                return JdSync.exportRecords(context);
            case SyncProtocol.RECORD_JD_CONFIG:
                return JdSync.exportConfig(context);
            case SyncProtocol.RECORD_JD_RESUME:
                return JdSync.exportResume(context);
            default:
                return "";
        }
    }

    /** 把对端的 JSON 合并进本机；合并口径见各类仓库自己的说明。 */
    public static Result merge(Context context, byte recordType, String json) {
        switch (recordType) {
            case SyncProtocol.RECORD_CHECKIN: {
                int added = new CheckInManager(context).mergeFromJson(json);
                return added < 0
                        ? Result.fail("打卡记录 JSON 解析失败")
                        : new Result(true, "打卡记录合并完成，新增 " + added + " 条");
            }
            case SyncProtocol.RECORD_TRIP: {
                int added = new TripHistoryManager(context).mergeFromJson(json);
                return added < 0
                        ? Result.fail("行程记录 JSON 解析失败")
                        : new Result(true, "行程记录合并完成，新增 " + added + " 条");
            }
            case SyncProtocol.RECORD_JD_RECORDS: {
                JdSync.Outcome outcome = JdSync.mergeRecords(context, json);
                return new Result(outcome.ok, outcome.message);
            }
            case SyncProtocol.RECORD_JD_CONFIG: {
                JdSync.Outcome outcome = JdSync.mergeConfig(context, json);
                return new Result(outcome.ok, outcome.message);
            }
            case SyncProtocol.RECORD_JD_RESUME: {
                JdSync.Outcome outcome = JdSync.mergeResume(context, json);
                return new Result(outcome.ok, outcome.message);
            }
            default:
                return Result.fail("不认识的记录类型：" + recordType);
        }
    }
}
