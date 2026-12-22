// ============================================================
//  信息面板（站点详情）
// ============================================================
// ============================================================
//  信息面板（站点详情）
// ============================================================
function showStationInfo(name: string, dirKeys: string[]): void {
    const panel = d3.select("#info-panel");
    const content = d3.select("#info-content");

    const lineMap = new Map();
    dirKeys.forEach(k => {
        const dir = rawDirections.find(d => d.key === k);
        if (dir) {
            if (!lineMap.has(dir.displayName)) {
                lineMap.set(dir.displayName, dir.color);
            }
        }
    });

    const sortedEntries = Array.from(lineMap.entries()).sort((a, b) => compareLineName(a[0], b[0]));

    let cardsHtml = '';
    sortedEntries.forEach(([displayName, color]) => {
        const textColor = getContrastTextColor(color);
        cardsHtml += `<span class="line-tag" style="background-color:${color}; color:${textColor};">${displayName}</span>`;
    });

    const count = sortedEntries.length;
    content.html(`
        <div><strong>${name}</strong></div>
        <div style="color:#666;font-size:12px;">途经线路 ${count} 条</div>
        <div class="line-tag-container">${cardsHtml}</div>
    `);
    panel.style("display", "block");
}

d3.select("#info-close").on("click", function() {
    d3.select("#info-panel").style("display", "none");
});
