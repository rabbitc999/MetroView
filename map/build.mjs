#!/usr/bin/env node
// ============================================================
//  map 前端构建脚本（零依赖，仅需 Node.js 22.13+ 内置的 TS 类型擦除）
//
//  1. 按 MODULES 顺序读取 map/src/*.ts
//  2. 用 node:module.stripTypeScriptTypes 去类型
//  3. 拼成普通全局脚本，语法自检后写入 app/src/main/assets/html/map.js
//  4. 把 map.html / map.css 同步到 assets/html
//     （d3.min.js 为 WebView 离线依赖，直接保留在 assets/html/ 中并入库跟踪）
//
//  用法：
//    node map/build.mjs           # 生成到 app/src/main/assets/html
//    node map/build.mjs --check   # 只校验源码可编译且 assets/html 已是最新
// ============================================================

import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';
import { stripTypeScriptTypes } from 'node:module';

// Node 的类型擦除仍标记为实验能力，构建脚本自行吞掉这一条提示。
const rawEmitWarning = process.emitWarning;
process.emitWarning = function patchedEmitWarning(warning, ...args) {
    const type = typeof args[0] === 'string' ? args[0] : args[0] && args[0].type;
    if (type === 'ExperimentalWarning' || String(warning).includes('stripTypeScriptTypes')) {
        return;
    }
    return rawEmitWarning.call(process, warning, ...args);
};

const MAP_DIR = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(MAP_DIR, '..');
const SRC_DIR = path.join(MAP_DIR, 'src');
const MAP_ASSETS_DIR = path.join(ROOT, 'app', 'src', 'main', 'assets', 'html');
const CHECK_ONLY = process.argv.includes('--check');

// 拼接顺序即运行顺序：状态与纯函数在前，入口 main.ts 最后。
const MODULES = [
    'types.ts',
    'state.ts',
    'history.ts',
    'geometry.ts',
    'sizing.ts',
    'background.ts',
    'network.ts',
    'route.ts',
    'styles.ts',
    'render.ts',
    'bridge.ts',
    'ui.ts',
    'main.ts',
];

// 静态页面资源：map/ 下同名文件 → assets/html/ 同名文件
// d3.min.js 不在此列：它保留在 assets/html/ 原处（Android 内部 WebView 不联网）。
const STATIC_FILES = ['map.html', 'map.css'];
const REQUIRED_ASSETS = ['d3.min.js'];

function fail(message) {
    console.error(`map build 失败：${message}`);
    process.exit(1);
}

function readText(file) {
    return fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, '');
}

function buildBundle() {
    if (typeof stripTypeScriptTypes !== 'function') {
        fail('当前 Node.js 不支持 stripTypeScriptTypes，请升级到 Node.js 22.13+');
    }
    const present = fs.readdirSync(SRC_DIR).filter(f => f.endsWith('.ts')).sort();
    const missing = present.filter(f => !MODULES.includes(f));
    if (missing.length) {
        fail(`map/src 存在未纳入 MODULES 的模块：${missing.join(', ')}`);
    }
    const absent = MODULES.filter(f => !present.includes(f));
    if (absent.length) {
        fail(`MODULES 中的模块不存在：${absent.join(', ')}`);
    }

    const parts = [];
    for (const name of MODULES) {
        const file = path.join(SRC_DIR, name);
        const source = readText(file);
        let code;
        try {
            code = stripTypeScriptTypes(source, { mode: 'transform' });
        } catch (err) {
            fail(`编译 ${name} 失败：${err && err.message ? err.message : err}`);
        }
        parts.push(`// ---- ${name} ----\n${code.trimEnd()}\n`);
    }

    // 保持普通全局脚本语义（与拆分前一致）：工具页 / 预览页仍可访问
    // 顶层函数与变量，不额外包 IIFE。
    const bundle = [
        '// 此文件由 map/build.mjs 从 map/src/*.ts 生成，请勿直接修改。',
        parts.join('\n'),
        '',
    ].join('\n');

    // 用 V8 解析一遍，确保输出是合法 JS（不执行）。
    try {
        new vm.Script(bundle, { filename: 'map.js' });
    } catch (err) {
        fail(`生成的 map.js 语法非法：${err && err.message ? err.message : err}`);
    }
    return bundle;
}

function collectOutputs() {
    const outputs = new Map();
    outputs.set(path.join(MAP_ASSETS_DIR, 'map.js'), buildBundle());
    for (const name of STATIC_FILES) {
        outputs.set(path.join(MAP_ASSETS_DIR, name), readText(path.join(MAP_DIR, name)));
    }
    return outputs;
}

function main() {
    if (!fs.existsSync(MAP_ASSETS_DIR)) {
        fail(`输出目录不存在：${MAP_ASSETS_DIR}`);
    }
    for (const name of REQUIRED_ASSETS) {
        if (!fs.existsSync(path.join(MAP_ASSETS_DIR, name))) {
            fail(`缺少 assets/html/${name}（Android 内部 WebView 不联网，必须随包保留）`);
        }
    }
    const outputs = collectOutputs();
    const drift = [];
    let bundleBytes = 0;
    for (const [target, content] of outputs) {
        if (target.endsWith('map.js')) bundleBytes = Buffer.byteLength(content, 'utf8');
        const old = fs.existsSync(target) ? readText(target) : null;
        if (old === content) continue;
        if (CHECK_ONLY) {
            drift.push(path.relative(ROOT, target));
        } else {
            fs.writeFileSync(target, content, 'utf8');
            console.log(`写入 ${path.relative(ROOT, target)}`);
        }
    }

    if (CHECK_ONLY) {
        if (drift.length) {
            fail(`assets/html 与 map/ 源码不一致，先运行 node map/build.mjs：${drift.join(', ')}`);
        }
        console.log(`map 前端校验通过：${MODULES.length} 个模块，map.js ${(bundleBytes / 1024).toFixed(1)} KB`);
        return;
    }
    console.log(`map 前端构建完成：${MODULES.length} 个模块 -> assets/html/map.js ${(bundleBytes / 1024).toFixed(1)} KB`);
}

main();
