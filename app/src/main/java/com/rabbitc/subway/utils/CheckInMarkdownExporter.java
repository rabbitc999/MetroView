package com.rabbitc.subway.utils;

import android.content.Context;

import com.rabbitc.subway.data.CheckInRecord;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 把打卡记录导出为 Markdown 文档。
 *
 * <p>文件保存在应用外部私有目录 Download 子目录下，
 * 命名格式为「打卡记录_YYYY-MM.md」（导出全部时为「打卡记录_全部.md」）。
 * 备注与小作文按 Markdown 原文写入，导出后保留加粗、列表等格式。</p>
 */
public final class CheckInMarkdownExporter {

    /**
     * 创建 CheckInMarkdownExporter 实例，初始化内部状态。
     */
    private CheckInMarkdownExporter() {
    }

    /**
     * 导出记录为 Markdown 文件。
     *
     * @param records   要导出的记录（调用方决定全部还是本月）
     * @param monthOnly true 时文件名按当前月份命名
     * @return 写入成功的文件，失败返回 null
     */
    public static File export(Context context, List<CheckInRecord> records, boolean monthOnly) {
        String month = new SimpleDateFormat("yyyy-MM", Locale.getDefault()).format(new Date());
        String fileName = monthOnly ? "打卡记录_" + month + ".md" : "打卡记录_全部.md";
        File dir = new File(context.getExternalFilesDir(null), "Download");
        if (!dir.exists() && !dir.mkdirs()) {
            dir = context.getExternalFilesDir(null);
        }
        if (dir == null) return null;
        File outFile = new File(dir, fileName);

        StringBuilder md = new StringBuilder();
        md.append("# 打卡记录\n\n");
        if (monthOnly) {
            md.append("> 导出月份：").append(month).append("，共 ").append(records.size()).append(" 条\n\n");
        } else {
            md.append("> 导出时间：")
                    .append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date()))
                    .append("，共 ").append(records.size()).append(" 条\n\n");
        }

        SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
        for (CheckInRecord r : records) {
            String date = (r.date == null || r.date.isEmpty())
                    ? new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date(r.timestamp))
                    : r.date;
            md.append("## ").append(date).append(' ')
                    .append(r.station == null ? "" : r.station).append("站");
            if (r.city != null && !r.city.isEmpty()) {
                md.append("（").append(r.city).append("）");
            }
            md.append("\n\n");

            md.append("- 时间：").append(timeFmt.format(new Date(r.timestamp))).append('\n');
            md.append("- 距离：").append(r.getDistanceText()).append('\n');
            int photoCount = r.images != null ? r.images.size()
                    : (r.imageBase64 != null && !r.imageBase64.isEmpty() ? 1 : 0);
            md.append("- 照片：").append(photoCount).append(" 张\n");
            if (r.note != null && !r.note.isEmpty()) {
                md.append("- 备注：").append(r.note.trim()).append('\n');
            }
            md.append('\n');
            if (r.essay != null && !r.essay.isEmpty()) {
                md.append(r.essay.trim()).append("\n\n");
            }
            md.append("---\n\n");
        }

        try (OutputStreamWriter writer = new OutputStreamWriter(
                /**
                 * 文件output流。
                 *
                 * @param outFile out文件 参数
                 * @return 处理结果
                 */
                new FileOutputStream(outFile), StandardCharsets.UTF_8)) {
            writer.write(md.toString());
            return outFile;
        } catch (IOException e) {
            return null;
        }
    }
}
