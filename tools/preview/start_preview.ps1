# 启动电脑版地铁线路图预览
#
#   powershell -ExecutionPolicy Bypass -File tools/preview/start_preview.ps1
#
# 为什么要起服务器：预览页用 fetch() 读城市 JSON，file:// 下会被同源策略挡住。
# 服务根目录是**仓库根**，这样 index.html 里的
#   ../../app/src/main/assets/ 和 ../../app/src/tiles/
# 才能按相对路径解析到真实文件。

param(
    [int]$Port = 8731,
    [switch]$NoBrowser
)

$ErrorActionPreference = 'Stop'

# 仓库根 = 本脚本上两级的上一级（tools/preview -> tools -> 仓库根）
$repoRoot = Resolve-Path (Join-Path $PSScriptRoot '..\..')
$url = "http://127.0.0.1:$Port/tools/preview/index.html"

if (-not (Test-Path (Join-Path $repoRoot 'app/src/main/assets/html/map.js'))) {
    throw "在 $repoRoot 下没找到 app/src/main/assets/html/map.js，先在仓库根执行 node map/build.mjs。"
}

Write-Host ""
Write-Host "  地铁线路图 · 电脑版预览" -ForegroundColor Cyan
Write-Host "  服务目录：$repoRoot"
Write-Host "  地址    ：$url"
Write-Host ""
Write-Host "  滚轮缩放 · 拖拽平移 · Home 重置 · 顶栏切城市/未来模式" -ForegroundColor DarkGray
Write-Host "  按 Ctrl+C 停止。" -ForegroundColor DarkGray
Write-Host ""

if (-not $NoBrowser) {
    Start-Job -ScriptBlock {
        param($u)
        Start-Sleep -Milliseconds 900   # 等监听就绪
        Start-Process $u
    } -ArgumentList $url | Out-Null
}

# HttpListener（.NET 自带，不需要 Python/Node）
$listener = [System.Net.HttpListener]::new()
$listener.Prefixes.Add("http://127.0.0.1:$Port/")

$mime = @{
    '.html' = 'text/html; charset=utf-8'
    '.js'   = 'text/javascript; charset=utf-8'
    '.css'  = 'text/css; charset=utf-8'
    '.json' = 'application/json; charset=utf-8'
    '.webp' = 'image/webp'
    '.png'  = 'image/png'
    '.jpg'  = 'image/jpeg'
    '.svg'  = 'image/svg+xml'
}

try {
    $listener.Start()
    while ($listener.IsListening) {
        $ctx = $listener.GetContext()
        $req = $ctx.Request
        $res = $ctx.Response
        try {
            $rel = [System.Uri]::UnescapeDataString($req.Url.AbsolutePath).TrimStart('/')
            if ([string]::IsNullOrWhiteSpace($rel)) { $rel = 'tools/preview/index.html' }
            $full = Join-Path $repoRoot $rel

            # 只允许读仓库内的文件
            $resolved = [System.IO.Path]::GetFullPath($full)
            if (-not $resolved.StartsWith([System.IO.Path]::GetFullPath($repoRoot), 'OrdinalIgnoreCase')) {
                $res.StatusCode = 403
                $res.Close()
                continue
            }

            if (Test-Path $resolved -PathType Leaf) {
                $ext = [System.IO.Path]::GetExtension($resolved).ToLowerInvariant()
                $res.ContentType = if ($mime.ContainsKey($ext)) { $mime[$ext] } else { 'application/octet-stream' }
                $res.Headers.Add('Cache-Control', 'no-store')
                $bytes = [System.IO.File]::ReadAllBytes($resolved)
                $res.ContentLength64 = $bytes.Length
                $res.OutputStream.Write($bytes, 0, $bytes.Length)
            } else {
                $res.StatusCode = 404
                $msg = [System.Text.Encoding]::UTF8.GetBytes("404 Not Found: $rel")
                $res.ContentLength64 = $msg.Length
                $res.OutputStream.Write($msg, 0, $msg.Length)
            }
        } catch {
            Write-Host "  请求出错：$($_.Exception.Message)" -ForegroundColor Yellow
            try { $res.StatusCode = 500 } catch {}
        } finally {
            try { $res.Close() } catch {}
        }
    }
} finally {
    if ($listener.IsListening) { $listener.Stop() }
    $listener.Close()
    Write-Host ""
    Write-Host "  已停止。" -ForegroundColor DarkGray
}
