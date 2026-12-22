// ============================================================
//  交互模式与样式
//  命中测试、缩放样式更新、线路高亮、全图/路线模式、视图缩放。
// ============================================================
// ============================================================
//  交互函数（与 Android 共用）
// ============================================================
function shouldRespondToEvent(station: StationRender): boolean {
    // 交互命中测试与当前显示模式保持一致，避免隐藏线路仍响应点击。
    if (currentMode === 'all') {
        return true;
    }
    if (currentMode === 'highlight') {
        return station.dirKeys.some(k => {
            const gk = dirKeyToGroupKey.get(k);
            return gk === currentHighlightGroupKey;
        });
    }
    if (currentMode === 'route') {
        return routeStationSet.has(station.name);
    }
    return true;
}

function updateStyles(k: number): void {
    // 所有尺寸走统一体系：目标屏幕 CSS px -> pxAttr() 换算成组内 attr
    //（含 DPR 对齐），字号/圆/线宽随 relK 次线性缩放。
    const highlightFactor = 0.5;
    const dimFactor = 0.4;

    const scaledWidth = pxAttr(lineStrokeScreenPx(k), k);

    const isHighlight = (currentMode === 'highlight');
    const isRoute = (currentMode === 'route');

    pathGroup.selectAll(".service-overlay path, .segment-overlay path, .fare-overlay path")
        .attr("opacity", d => isRoute || (isHighlight && d.groupKey !== currentHighlightGroupKey) ? 0.1 : 1);
    // 叠加层宽度跟着主线走：放大/缩小、高亮收缩都同步，否则胶囊会脱离线宽
    refreshOverlayWidths(scaledWidth, isHighlight, dimFactor, highlightFactor, currentHighlightGroupKey);

    // 虚线方向：dash 长度跟线宽走，否则短于线宽会被糊成实线
    attrIfChanged(pathElements, "stroke-dasharray", d => {
        if (!d.dashed) return null;
        const w = (isHighlight && d.groupKey === currentHighlightGroupKey)
            ? scaledWidth * highlightFactor
            : (isHighlight ? scaledWidth * dimFactor : scaledWidth);
        return (w * 1) + "," + (w * 1);
    });

    // 线路样式
    attrIfChanged(pathElements, "stroke-width", d => {
        if (isHighlight && d.groupKey === currentHighlightGroupKey) {
            return scaledWidth * highlightFactor;
        } else if (isHighlight) {
            return scaledWidth * dimFactor;
        } else {
            return scaledWidth;
        }
    });
    pathElements
        .attr("opacity", d => {
            if (isHighlight && d.groupKey === currentHighlightGroupKey) {
                return 1;
            } else if (isHighlight) {
                return 0.1;
            } else if (isRoute) {
                return 0.1;
            } else {
                return 1;
            }
        });

    // 站点圆
    attrIfChanged(stationCircles, "r", d => pxAttr(stationRadiusOf(d, k), k));
    stationCircles.attr("opacity", d => {
        // 现在/未来模式下，只被隐藏方向服务的站不画（例如未来线的规划站）
        if (!historyMode && !d.dirKeys.some(k => dirKeyVisible.has(k))) return 0;
        if (currentMode === 'all') {
            return 1;
        }
        if (isHighlight) {
            const visibleKeys = d.dirKeys.filter(k => dirKeyVisible.has(k));
            if (visibleKeys.length === 0) return 0;
            const belongs = visibleKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        if (isRoute) {
            return routeStationSet.has(d.name) ? 1 : 0;
        }
        return 1;
    });

    // 站点标签
    stationLabels.attr("opacity", d => {
        if (!historyMode && !d.dirKeys.some(k => dirKeyVisible.has(k))) return 0;
        if (currentMode === 'all') {
            return 1;
        }
        if (isRoute) {
            return routeStationSet.has(d.name) ? 1 : 0;
        }
        if (isHighlight) {
            const visibleKeys = d.dirKeys.filter(k => dirKeyVisible.has(k));
            if (visibleKeys.length === 0) return 0;
            const belongs = visibleKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        return 1;
    });

    // 平台坐标圆圈随缩放调整大小
    if (platformCircles) {
        platformCircles
            .attr("r", pxAttr(3, k))
            .attr("stroke-width", pxAttr(1, k));
    }

    // 换乘标记在只看某条线/路线模式时一并压到 10%
    if (transferShapeGroup) {
        // 只看某条线时：只保留这条线的换乘标记，其余压到 10%
        transferShapeGroup.selectAll("path").attr("opacity", s => {
            if (isRoute) return 0.1;
            if (isHighlight) {
                const has = ((s && s.lines) || []).some(lid =>
                    lineIdToGroupKey.get(lid) === currentHighlightGroupKey);
                return has ? 1 : 0.1;
            }
            return 1;
        });
    }

    // 临时图层
    tempLineGroup.selectAll(".temp-line")
        .attr("stroke-width", pxAttr(3, k));
    tempLineGroup.selectAll(".temp-marker")
        .attr("r", pxAttr(4, k));
    styleRouteLayer(k);
}

function applyStylesSmoothly(k: number): void {
    // ---- 以下所有计算与 updateStyles 完全一致 ----
    const highlightFactor = 0.5;
    const dimFactor = 0.4;

    const scaledWidth = pxAttr(lineStrokeScreenPx(k), k);

    const isHighlight = (currentMode === 'highlight');
    const isRoute = (currentMode === 'route');

    // 线路样式（与原来完全一样）
    pathGroup.selectAll(".service-overlay path, .segment-overlay path, .fare-overlay path")
        .attr("opacity", d => isRoute || (isHighlight && d.groupKey !== currentHighlightGroupKey) ? 0.1 : 1);
    // 叠加层宽度跟着主线走：放大/缩小、高亮收缩都同步，否则胶囊会脱离线宽
    refreshOverlayWidths(scaledWidth, isHighlight, dimFactor, highlightFactor, currentHighlightGroupKey);

    attrIfChanged(pathElements, "stroke-width", d => {
        if (isHighlight && d.groupKey === currentHighlightGroupKey) {
            return scaledWidth * highlightFactor;
        } else if (isHighlight) {
            return scaledWidth * dimFactor;
        } else {
            return scaledWidth;
        }
    });
    pathElements
        .attr("opacity", d => {
            if (isHighlight && d.groupKey === currentHighlightGroupKey) {
                return 1;
            } else if (isHighlight) {
                return 0.1;
            } else if (isRoute) {
                return 0.1;
            } else {
                return 1;
            }
        });

    // 站点圆
    attrIfChanged(stationCircles, "r", d => pxAttr(stationRadiusOf(d, k), k));
    stationCircles.attr("opacity", d => {
        // 现在/未来模式下，只被隐藏方向服务的站不画（例如未来线的规划站）
        if (!historyMode && !d.dirKeys.some(k => dirKeyVisible.has(k))) return 0;
        if (currentMode === 'all') {
            return 1;
        }
        if (isHighlight) {
            const visibleKeys = d.dirKeys.filter(k => dirKeyVisible.has(k));
            if (visibleKeys.length === 0) return 0;
            const belongs = visibleKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        if (isRoute) {
            return routeStationSet.has(d.name) ? 1 : 0;
        }
        return 1;
    });

    // 站点标签
    stationLabels.attr("opacity", d => {
        if (!historyMode && !d.dirKeys.some(k => dirKeyVisible.has(k))) return 0;
        if (currentMode === 'all') {
            return 1;
        }
        if (isRoute) {
            return routeStationSet.has(d.name) ? 1 : 0;
        }
        if (isHighlight) {
            const visibleKeys = d.dirKeys.filter(k => dirKeyVisible.has(k));
            if (visibleKeys.length === 0) return 0;
            const belongs = visibleKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        return 1;
    });

    // 平台坐标圆圈随缩放调整大小
    if (platformCircles) {
        platformCircles
            .attr("r", pxAttr(3, k))
            .attr("stroke-width", pxAttr(1, k));
    }

    // 换乘标记在只看某条线/路线模式时一并压到 10%
    if (transferShapeGroup) {
        // 只看某条线时：只保留这条线的换乘标记，其余压到 10%
        transferShapeGroup.selectAll("path").attr("opacity", s => {
            if (isRoute) return 0.1;
            if (isHighlight) {
                const has = ((s && s.lines) || []).some(lid =>
                    lineIdToGroupKey.get(lid) === currentHighlightGroupKey);
                return has ? 1 : 0.1;
            }
            return 1;
        });
    }

    // 临时图层
    tempLineGroup.selectAll(".temp-line")
        .attr("stroke-width", pxAttr(3, k));
    tempLineGroup.selectAll(".temp-marker")
        .attr("r", pxAttr(4, k));
    styleRouteLayer(k);
}

function highlightLine(groupKey: string): void {
    if (currentMode === 'highlight' && currentHighlightGroupKey === groupKey) {
        if (routeStationNames.length > 0) {
            setRouteMode();
        } else {
            setAllMode();
        }
        return;
    }

    currentMode = 'highlight';
    currentHighlightGroupKey = groupKey;
    tempLineGroup.selectAll("*").remove();

    const merged = mergedLines.find(m => m.displayName === groupKey);
    if (merged) {
        const points = merged.stationNames
            .map(name => {
                const found = stationByName.get(name);
                return found ? { x: found.x, y: found.y } : null;
            })
            .filter(p => p !== null);
        if (points.length > 0) {
            zoomToPoints(points);
        }
    }

    updateStyles(currentZoomK);
}

function setAllMode(): void {
    currentMode = 'all';
    currentHighlightGroupKey = 'all';
    tempLineGroup.selectAll("*").remove();
    // 退出路线模式必须把遮罩一起清掉，否则整张图会一直灰着
    if (window.__routeMaskG) {
        window.__routeMaskG.remove();
        window.__routeMaskG = null;
    }
    updateStyles(currentZoomK);
    zoomToPoints(null);
}

function setRouteMode(): void {
    if (routeStationNames.length > 0) {
        currentMode = 'route';
        currentHighlightGroupKey = 'all';
        drawTempLine(routeStationNames, true);
        updateStyles(currentZoomK);
    } else {
        setAllMode();
    }
}

function zoomToPoints(points: Array<{ x: number; y: number }> | null): void {
    let targetBounds;
    if (!points || points.length === 0) {
        targetBounds = globalBounds;
    } else {
        const xs = points.map(p => p.x);
        const ys = points.map(p => p.y);
        targetBounds = {
            minX: Math.min(...xs),
            maxX: Math.max(...xs),
            minY: Math.min(...ys),
            maxY: Math.max(...ys)
        };
    }
    if (!targetBounds) return;

    const { minX, maxX, minY, maxY } = targetBounds;
    const rangeX = maxX - minX || 1;
    const rangeY = maxY - minY || 1;
    const centerX = (minX + maxX) / 2;
    const centerY = (minY + maxY) / 2;

    const margin = 10;
    const w = window.innerWidth;
    const h = window.innerHeight;

    // 「看全图」把整张线网装进视野（contain），否则边缘站点会被切掉。
    const scaleX = (w - 2 * margin) / rangeX;
    const scaleY = (h - 2 * margin) / rangeY;
    const fitScale = Math.min(scaleX, scaleY, 10);

    const transform = d3.zoomIdentity
        .translate(w / 2 - centerX * fitScale, h / 2 - centerY * fitScale)
        .scale(fitScale);

    svg.transition().duration(500).call(zoomBehavior.transform, transform);
}
