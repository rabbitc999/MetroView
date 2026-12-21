//! MetroEditor 本地服务（单城市编辑器）
//! - POST /api/file/open      原生「打开」对话框 → 读 JSON，注册静态根，返回 token/baseUrl
//! - POST /api/file/save      原子写盘（带 .bak 备份）
//! - POST /api/file/save-as   原生「另存为」对话框 → 写盘并重新注册
//! - POST /api/amap           AMap POI 在线代理（types=150500，避免 CORS 与散落 key）
//! - GET  /localfs/{token}/…  会话静态文件服务（basemap.dir 相对路径解析用）
//! - /                        前端 dist（production；dev 走 vite 5173）

use axum::{
    extract::{Path as AxumPath, State},
    http::{header, StatusCode},
    response::IntoResponse,
    routing::{get, post},
    Json, Router,
};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};
use tower_http::cors::CorsLayer;
use tower_http::services::ServeDir;

#[derive(Clone)]
/// 全局应用状态：高德 key 与静态会话根目录表。
struct AppState {
    amap_key: String,
    /// token -> 静态根目录（打开文件时注册其祖父目录，保证 basemap 的 ../ 可解析）
    roots: Arc<Mutex<HashMap<String, PathBuf>>>,
}

/// 读取高德 API key，允许用环境变量覆盖。
fn default_key() -> String {
    // 与 MetroAndroid tools/geo_amap.py 保持一致；可用 AMAP_KEY 覆盖
    std::env::var("AMAP_KEY").unwrap_or_else(|_| "e9116d60f87787a53d66b9a79afecf4a".into())
}

/// 启动本地 HTTP 服务并注册全部 API 路由。
#[tokio::main]
async fn main() {
    let state = AppState {
        amap_key: default_key(),
        roots: Arc::new(Mutex::new(HashMap::new())),
    };
    let app = Router::new()
        .route("/api/file/open", post(file_open))
        .route("/api/file/save", post(file_save))
        .route("/api/file/save-as", post(file_save_as))
        .route("/api/amap", post(amap_proxy))
        .route("/api/tiles/download", post(tiles_download))
        .route("/localfs/{token}/{*rest}", get(localfs))
        .fallback_service(ServeDir::new("dist").append_index_html_on_directories(true))
        .layer(CorsLayer::permissive())
        .with_state(state);

    let addr: SocketAddr = "127.0.0.1:5174".parse().unwrap();
    println!("MetroEditor server on http://{addr}");
    let listener = tokio::net::TcpListener::bind(addr).await.unwrap();
    axum::serve(listener, app).await.unwrap();
}

// ---------------------------------------------------------------- 文件

#[derive(Serialize)]
#[allow(non_snake_case)]
/// 打开文件的响应：内容、路径、会话 token 与 baseUrl。
struct OpenResult {
    path: String,
    content: String,
    token: String,
    /// 传给 map.js 的 baseUrl（静态根下的相对 URL）
    baseUrl: String,
}

/// 为打开的文件注册静态会话根，返回 token 与 baseUrl。
fn register_root(state: &AppState, json_path: &Path) -> (String, String) {
    use std::time::{SystemTime, UNIX_EPOCH};
    let json_dir = json_path.parent().unwrap_or(Path::new("."));
    // 根取「json 所在目录的父目录」：basemap.dir 通常是 ../netmap/…
    let root = json_dir.parent().unwrap_or(json_dir).to_path_buf();
    let token = format!(
        "s{}",
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    );
    state.roots.lock().unwrap().insert(token.clone(), root.clone());
    // baseUrl = /localfs/<token>/<jsonDirName>/<fileName>
    let dir_name = json_dir
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("");
    let file_name = json_path.file_name().and_then(|s| s.to_str()).unwrap_or("");
    let base = if dir_name.is_empty() {
        format!("/localfs/{}/{}", token, file_name)
    } else {
        format!("/localfs/{}/{}/{}", token, dir_name, file_name)
    };
    (token, base)
}

/// 在阻塞线程池中弹原生对话框，避免卡住异步运行时。
async fn with_dialog_blocking<T: Send + 'static>(
    f: impl FnOnce() -> Option<T> + Send + 'static,
) -> Option<T> {
    tokio::task::spawn_blocking(f).await.ok()?
}

#[derive(Deserialize)]
/// 打开请求体：可选起始目录与直接打开的路径。
struct OpenReq {
    #[serde(default)]
    start_dir: Option<String>,
    /// 可选：直接打开指定路径（跳过对话框，便于脚本调用）
    #[serde(default)]
    path: Option<String>,
}

/// 处理打开地图请求：选文件、读内容并注册静态会话。
async fn file_open(
    State(state): State<AppState>,
    Json(req): Json<OpenReq>,
) -> Result<Json<OpenResult>, (StatusCode, String)> {
    let picked = if let Some(p) = req.path.clone() {
        PathBuf::from(p)
    } else {
        let start = req.start_dir.clone();
        with_dialog_blocking(move || {
            let mut d = rfd::FileDialog::new()
                .add_filter("地图 JSON", &["json"])
                .set_title("打开城市地图 JSON");
            if let Some(s) = start {
                d = d.set_directory(s);
            }
            d.pick_file()
        })
        .await
        .ok_or((StatusCode::BAD_REQUEST, "已取消".into()))?
    };

    let content = std::fs::read_to_string(&picked)
        .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, format!("读取失败: {e}")))?;
    // 校验 JSON
    let _: serde_json::Value = serde_json::from_str(&content)
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("JSON 不合法: {e}")))?;
    let (token, base) = register_root(&state, &picked);
    Ok(Json(OpenResult {
        path: picked.display().to_string().replace('\\', "/"),
        content,
        token,
        baseUrl: base,
    }))
}

#[derive(Deserialize)]
/// 保存请求体：目标路径与文件内容。
struct SaveReq {
    path: String,
    content: String,
}

/// 处理保存请求：先备份再原子写盘。
async fn file_save(Json(req): Json<SaveReq>) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    let p = PathBuf::from(&req.path);
    serde_json::from_str::<serde_json::Value>(&req.content)
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("JSON 不合法: {e}")))?;
    if p.exists() {
        // 覆盖前留一份备份：地图 JSON 是手工维护的数据，写坏后要能回滚。
        let bak = p.with_extension("json.bak");
        let _ = std::fs::copy(&p, bak);
    }
    let tmp = p.with_extension("json.tmp");
    // 前端已按原始缩进格式化好，直接写原文，不经过 serde 重序列化（避免压平缩进）
    std::fs::write(&tmp, req.content.as_bytes())
        .and_then(|_| std::fs::rename(&tmp, &p))
        .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, format!("写入失败: {e}")))?;
    Ok(Json(serde_json::json!({ "ok": true })))
}

#[derive(Deserialize)]
/// 另存为请求体：建议文件名与文件内容。
struct SaveAsReq {
    suggested_name: String,
    content: String,
}

/// 处理另存为请求：选路径、写盘并重新注册会话。
async fn file_save_as(
    State(state): State<AppState>,
    Json(req): Json<SaveAsReq>,
) -> Result<Json<OpenResult>, (StatusCode, String)> {
    let name = req.suggested_name.clone();
    let picked = with_dialog_blocking(move || {
        rfd::FileDialog::new()
            .add_filter("地图 JSON", &["json"])
            .set_title("另存为")
            .set_file_name(&name)
            .save_file()
    })
    .await
    .ok_or((StatusCode::BAD_REQUEST, "已取消".into()))?;

    serde_json::from_str::<serde_json::Value>(&req.content)
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("JSON 不合法: {e}")))?;
    std::fs::write(&picked, req.content.as_bytes())
        .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, format!("写入失败: {e}")))?;
    let (token, base) = register_root(&state, &picked);
    Ok(Json(OpenResult {
        path: picked.display().to_string().replace('\\', "/"),
        content: req.content,
        token,
        baseUrl: base,
    }))
}

// ---------------------------------------------------------------- 会话静态文件

/// 按会话 token 提供静态文件，限制在已注册根目录内。
async fn localfs(
    State(state): State<AppState>,
    AxumPath((token, rest)): AxumPath<(String, String)>,
) -> Result<impl IntoResponse, (StatusCode, String)> {
    let root = state
        .roots
        .lock()
        .unwrap()
        .get(&token)
        .cloned()
        .ok_or((StatusCode::NOT_FOUND, "会话不存在".into()))?;
    let full = root.join(&rest);
    let canon = full
        .canonicalize()
        .map_err(|_| (StatusCode::NOT_FOUND, "文件不存在".into()))?;
    let root_canon = root
        .canonicalize()
        .map_err(|_| (StatusCode::NOT_FOUND, "根目录不存在".into()))?;
    // 必须比较规范化后的路径：../ 或符号链接都能绕过字符串前缀检查。
    if !canon.starts_with(&root_canon) {
        return Err((StatusCode::FORBIDDEN, "越权路径".into()));
    }
    if !canon.is_file() {
        return Err((StatusCode::NOT_FOUND, "文件不存在".into()));
    }
    let body = std::fs::read(&canon)
        .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
    let mime = match canon.extension().and_then(|s| s.to_str()) {
        Some("json") => "application/json; charset=utf-8",
        Some("webp") => "image/webp",
        Some("png") => "image/png",
        Some("jpg") | Some("jpeg") => "image/jpeg",
        _ => "application/octet-stream",
    };
    Ok((
        [(header::CONTENT_TYPE, mime)],
        body,
    ))
}

// ---------------------------------------------------------------- AMap POI 在线代理

#[derive(Deserialize)]
/// 高德代理请求体：关键字、城市与页码。
struct AmapReq {
    keyword: String,
    #[serde(default)]
    city: Option<String>,
    #[serde(default)]
    page: Option<u32>,
}

/// 代理高德 POI 查询，避免前端暴露 key 与跨域问题。
async fn amap_proxy(
    State(state): State<AppState>,
    Json(req): Json<AmapReq>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    // 高德页码从 1 开始，0 会被接口当成非法参数。
    let page = req.page.unwrap_or(1).max(1);
    let url = format!(
        "https://restapi.amap.com/v3/place/text?key={}&keywords={}&city={}&types=150500&citylimit=true&offset=20&page={}",
        state.amap_key,
        urlencoding::encode(&req.keyword),
        req.city.as_deref().unwrap_or(""),
        page
    );
    let resp = reqwest::get(&url)
        .await
        .map_err(|e| (StatusCode::BAD_GATEWAY, format!("AMap 请求失败: {e}")))?
        .text()
        .await
        .map_err(|e| (StatusCode::BAD_GATEWAY, format!("AMap 读取失败: {e}")))?;
    let v: serde_json::Value = serde_json::from_str(&resp)
        .map_err(|e| (StatusCode::BAD_GATEWAY, format!("AMap 响应解析失败: {e}")))?;
    Ok(Json(v))
}

// ---------------------------------------------------------------- 在线瓦片下载 + zip 打包
// 输出结构与 App assets/netmap/<城市>/basemap/ 完全一致：
//   {z}/{x}/{y}.{ext}  +  basemap.json（元数据，供人工核对；city JSON 的 basemap.dir 指向解压目录）

#[derive(Deserialize)]
/// 瓦片下载请求体：范围、缩放级别与样式。
struct TilesReq {
    name: String,
    /// [lonMin, latMin, lonMax, latMax]（WGS-84 或 GCJ 均可，瓦片网格按 GCJ 计，误差在半瓦片内）
    bbox: [f64; 4],
    zmin: u32,
    zmax: u32,
    /// webp / png / jpg
    ext: String,
    /// vector（矢量路网）/ satellite（卫星影像）
    style: String,
    /// 可选：直接指定 zip 输出路径（跳过保存对话框，便于脚本调用）
    #[serde(default)]
    out_zip: Option<String>,
}

/// AMap 瓦片 URL 模板（与 App basemap.json 的 url 字段同源）
fn tile_url(style: &str, z: u32, x: u32, y: u32) -> String {
    // AMap 用 4 个子域分摊请求，按瓦片列号取模即可稳定命中同一子域。
    let sub = (x % 4) + 1; // 0..3 → webrd01..04 / webst01..04
    match style {
        "satellite" => format!("https://webst0{sub}.is.autonavi.com/appmaptile?style=6&x={x}&y={y}&z={z}"),
        // App 现有 basemap 用的就是 webrd0x style=8（矢量路网）
        _ => format!("https://webrd0{sub}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}"),
    }
}

/// 经纬度 → Web 墨卡托瓦片号（GCJ 网格，AMap 口径）
fn lonlat2tile(lon: f64, lat: f64, z: u32) -> (u32, u32) {
    let n = 1u64 << z;
    let lat = lat.clamp(-85.05, 85.05).to_radians();
    let x = ((lon + 180.0) / 360.0 * n as f64).floor() as i64;
    let y = (((1.0 - (lat.tan() + 1.0 / lat.cos()).ln() / std::f64::consts::PI) / 2.0) * n as f64)
        .floor() as i64;
    (x.clamp(0, (n - 1) as i64) as u32, y.clamp(0, (n - 1) as i64) as u32)
}

/// 按请求范围统计需要下载的瓦片数量。
fn tile_count(req: &TilesReq) -> usize {
    // 每个缩放级别都要单独算瓦片数：跨级别不能共用行列范围。
    let mut total = 0usize;
    for z in req.zmin..=req.zmax {
        let (x0, y0) = lonlat2tile(req.bbox[0], req.bbox[3], z);
        let (x1, y1) = lonlat2tile(req.bbox[2], req.bbox[1], z);
        total += ((x1 - x0 + 1) as usize) * ((y1 - y0 + 1) as usize);
    }
    total
}

/// 下载一块瓦片并转成目标格式（AMap 返回 png/jpg；目标 webp 需转码）
async fn fetch_tile(
    client: &reqwest::Client,
    style: &str,
    ext: &str,
    z: u32, x: u32, y: u32,
) -> Result<Vec<u8>, String> {
    let url = tile_url(style, z, x, y);
    let bytes = client
        .get(&url)
        .timeout(std::time::Duration::from_secs(15))
        .send()
        .await
        .map_err(|e| e.to_string())?
        .error_for_status()
        .map_err(|e| e.to_string())?
        .bytes()
        .await
        .map_err(|e| e.to_string())?
        .to_vec();
    let target = ext.to_ascii_lowercase();
    if target == "webp" {
        // 源是 png/jpg，统一走 image 解码 → webp
        let img = image::load_from_memory(&bytes).map_err(|e| e.to_string())?;
        let mut buf: Vec<u8> = Vec::new();
        img.to_rgb8()
            .write_to(&mut std::io::Cursor::new(&mut buf), image::ImageFormat::WebP)
            .map_err(|e| e.to_string())?;
        Ok(buf)
    } else {
        Ok(bytes)
    }
}

/// 批量下载瓦片并打包成 zip，返回写入与失败统计。
async fn tiles_download(Json(req): Json<TilesReq>) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    let ext = req.ext.to_ascii_lowercase();
    if !matches!(ext.as_str(), "webp" | "png" | "jpg") {
        return Err((StatusCode::BAD_REQUEST, format!("不支持的 ext: {ext}")));
    }
    let style = if req.style == "satellite" { "satellite" } else { "vector" };
    if req.zmin < 3 || req.zmin > req.zmax || req.zmax > 17 {
        return Err((StatusCode::BAD_REQUEST, "z 范围应在 3~17 且 zmin<=zmax".into()));
    }
    let total = tile_count(&req);
    if total == 0 {
        return Err((StatusCode::BAD_REQUEST, "bbox 内没有瓦片".into()));
    }
    if total > 20000 {
        return Err((StatusCode::BAD_REQUEST, format!("瓦片数 {total} 超过上限 20000，请缩小 bbox 或 z 范围")));
    }

    // 输出位置：显式 out_zip 优先，否则弹保存对话框（阻塞任务）
    let zip_path: PathBuf = if let Some(p) = req.out_zip.clone() {
        PathBuf::from(p)
    } else {
        let suggested = format!("{}-basemap.zip", req.name);
        with_dialog_blocking(move || {
            rfd::FileDialog::new()
                .add_filter("ZIP", &["zip"])
                .set_title("保存底图瓦片包")
                .set_file_name(&suggested)
                .save_file()
        })
        .await
        .ok_or((StatusCode::BAD_REQUEST, "已取消".into()))?
    };

    // 逐级下载（并发 8），失败瓦片跳过并计数
    let client = reqwest::Client::builder()
        .user_agent("Mozilla/5.0 (MetroEditor)")
        .build()
        .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
    let mut jobs: Vec<(u32, u32, u32)> = Vec::new();
    for z in req.zmin..=req.zmax {
        let (x0, y0) = lonlat2tile(req.bbox[0], req.bbox[3], z);
        let (x1, y1) = lonlat2tile(req.bbox[2], req.bbox[1], z);
        for x in x0..=x1 {
            for y in y0..=y1 {
                jobs.push((z, x, y));
            }
        }
    }
    let mut written = 0usize;
    let mut failed = 0usize;
    let mut failures: Vec<String> = Vec::new();
    // 统一下载到临时目录 {tmp}/{z}/{x}/{y}.{ext}，打包完清理
    let work = std::env::temp_dir().join(format!(
        "metro-ed-tiles-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    for chunk in jobs.chunks(8) {
        let futs = chunk.iter().map(|&(z, x, y)| {
            let c = &client;
            let ext = &ext;
            async move { (z, x, y, fetch_tile(c, style, ext, z, x, y).await) }
        });
        let results = futures::future::join_all(futs).await;
        for (z, x, y, r) in results {
            match r {
                Ok(bytes) => {
                    let f = work.join(format!("{z}/{x}/{y}.{ext}"));
                    if std::fs::create_dir_all(f.parent().unwrap()).is_ok()
                        && std::fs::write(&f, bytes).is_ok()
                    {
                        written += 1;
                    } else {
                        failed += 1;
                    }
                }
                Err(e) => {
                    failed += 1;
                    if failures.len() < 5 {
                        failures.push(format!("{z}/{x}/{y}: {e}"));
                    }
                }
            }
        }
    }

    // 打包 zip：{name}/{z}/{x}/{y}.{ext} + basemap.json，解压即得 basemap 目录
    let base_dir_name = zip_path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("basemap")
        .to_string();
    let zf = std::fs::File::create(&zip_path)
        .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, format!("创建 zip 失败: {e}")))?;
    let mut zip = zip::ZipWriter::new(zf);
    let opts: zip::write::FileOptions<'_, ()> =
        zip::write::FileOptions::default().compression_method(zip::CompressionMethod::Stored);
    if let Ok(rd) = std::fs::read_dir(&work) {
        let mut zdirs: Vec<PathBuf> = rd.flatten().map(|e| e.path()).collect();
        zdirs.sort();
        for zdir in zdirs {
            let z = zdir.file_name().unwrap().to_str().unwrap().to_string();
            if let Ok(xdirs) = std::fs::read_dir(&zdir) {
                let mut xdirs: Vec<PathBuf> = xdirs.flatten().map(|e| e.path()).collect();
                xdirs.sort();
                for xd in xdirs {
                    let x = xd.file_name().unwrap_or_default().to_str().unwrap_or("").to_string();
                    if let Ok(yfiles) = std::fs::read_dir(&xd) {
                        for yf in yfiles.flatten() {
                            let fname = yf.file_name().to_str().unwrap_or("").to_string();
                            let rel = format!("{base_dir_name}/{z}/{x}/{fname}");
                            if zip.start_file(&rel, opts).is_ok() {
                                if let Ok(bytes) = std::fs::read(yf.path()) {
                                    let _ = std::io::Write::write_all(&mut zip, &bytes);
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    // 元数据 basemap.json（与 App assets/netmap/*/basemap.json 同格式）
    let meta = serde_json::json!({
        "source": "amap",
        "attribution": "© 高德地图",
        "tile_size": 256,
        "ext": ext,
        "zmin": req.zmin,
        "zmax": req.zmax,
        "bbox": req.bbox,
        "url": tile_url(style, 0, 0, 0).replacen("x=0&y=0&z=0", "x={x}&y={y}&z={z}", 1),
        "note": "预下载瓦片，仅本地使用；分发前请确认瓦片方的授权条款",
        "name": req.name,
    });
    let _ = zip.start_file(&format!("{base_dir_name}/basemap.json"), opts);
    let _ = std::io::Write::write_all(&mut zip, meta.to_string().as_bytes());
    let _ = zip.finish();
    let _ = std::fs::remove_dir_all(&work);

    Ok(Json(serde_json::json!({
        "zipPath": zip_path.display().to_string().replace('\\', "/"),
        "total": total,
        "written": written,
        "failed": failed,
        "failures": failures,
    })))
}
