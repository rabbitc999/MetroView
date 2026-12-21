/** 保存前数据一致性校验（P3/P4）：软检查，只提示不阻断 */

export interface ValidateIssue {
  level: "error" | "warn" | "info";
  msg: string;
}

/**
 * 保存前做数据一致性软校验，返回问题列表。
 *
 * @param data - 待校验的地图文档对象。
 */
export function validateData(data: any): ValidateIssue[] {
  const out: ValidateIssue[] = [];
  if (!data?.lines || !data?.stations) {
    out.push({ level: "error", msg: "缺少 lines 或 stations 字段" });
    return out;
  }
  // 先建站名集合，避免逐站遍历数组做 O(n²) 查找。
  const stationNames = new Set<string>((data.stations || []).map((s: any) => s.name));

  for (const [lineId, line] of Object.entries<any>(data.lines)) {
    const lineName = (line as any).name || lineId;
    const dirs: any[] = (line as any).direction || [];
    if (!dirs.length) {
      out.push({ level: "warn", msg: `${lineName}(${lineId}) 没有任何方向` });
      continue;
    }
    dirs.forEach((dir, di) => {
      const label = `${lineName} 方向${di + 1}（${dir.start || "?"}→${dir.end || "?"}）`;
      const sts: any[] = dir.station || [];

      // 站名都存在
      for (const st of sts) {
        if (!stationNames.has(st.name)) {
          out.push({ level: "error", msg: `${label}：引用了不存在的站「${st.name}」` });
        }
      }
      // start/end 与站序一致（pending 延伸端点属合法差异，只作 info 提示）
      if (sts.length) {
        if (dir.start !== sts[0].name || dir.end !== sts[sts.length - 1].name) {
          out.push({
            level: "info",
            msg: `${label}：start/end 与站序首尾不一致（若为 pending 延伸端点则属正常）`,
          });
        }
        // 断口 next：非末站 next 为空会禁行（终点站前一站尤其致命）
        for (let i = 0; i < sts.length - 1; i++) {
          if (sts[i].next == null) {
            out.push({
              level: "error",
              msg: `${label}：「${sts[i].name}」next 为空，会导致该区间禁行`,
            });
          }
        }
      }
      // 对向互逆（仅对能找到镜像的方向做一次校验，避免重复报）
      for (let dj = di + 1; dj < dirs.length; dj++) {
        const other = dirs[dj].station || [];
        if (other.length !== sts.length || !sts.length) continue;
        let rev = true;
        for (let k = 0; k < sts.length; k++) {
          if (other[k]?.name !== sts[sts.length - 1 - k].name) { rev = false; break; }
        }
        if (rev) {
          // 互逆方向：next 应互等
          for (let k = 0; k < sts.length - 1; k++) {
            const a = sts[k]?.next, b = other[other.length - 2 - k]?.next;
            if (a != null && b != null && Math.abs(a - b) > 0.02) {
              out.push({
                level: "warn",
                msg: `${label} 与方向${dj + 1} 互逆但 next 不一致：${sts[k].name} 侧 ${a} vs ${b}`,
              });
            }
          }
        }
      }
      // segment_types 的 from/to 应相邻
      for (const sg of dir.segment_types || []) {
        const fi = sts.findIndex((s) => s.name === sg.from);
        const ti = sts.findIndex((s) => s.name === sg.to);
        if (fi < 0 || ti < 0) {
          out.push({ level: "warn", msg: `${label}：segment_types 引用站不在站序（${sg.from}→${sg.to}）` });
        } else if (Math.abs(fi - ti) !== 1) {
          out.push({ level: "warn", msg: `${label}：segment_types（${sg.from}→${sg.to}）不是相邻站` });
        }
      }
      // waypoints.after / tangents key 应在站序
      for (const wp of dir.waypoints || []) {
        if (!sts.some((s) => s.name === wp.after)) {
          out.push({ level: "warn", msg: `${label}：waypoints.after「${wp.after}」不在站序` });
        }
      }
      for (const nm of Object.keys(dir.tangents || {})) {
        if (!sts.some((s) => s.name === nm)) {
          out.push({ level: "warn", msg: `${label}：tangents「${nm}」不在站序` });
        }
      }
    });
  }

  // stations[].lines 引用的线路 id
  for (const s of data.stations) {
    for (const e of s.lines || []) {
      if (!data.lines[e.id]) {
        out.push({ level: "warn", msg: `站点「${s.name}」的 lines 条目引用不存在的线路 ${e.id}` });
      }
    }
  }

  if (!out.length) out.push({ level: "info", msg: "校验通过：未发现引用缺失、断口 next 或互逆不一致问题" });
  return out;
}
