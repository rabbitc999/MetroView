# -*- coding: utf-8 -*-
"""模拟「另一台手机」，用同一套二进制协议和 MetroAndroid 对打。

两种角色：
  server  —— 本脚本当服务端，手机用「多端同步 → 开始接收」，再从电脑连 10.0.2.2:28080
  client  —— 本脚本当客户端，连手机上的「开始接收」（模拟器先 adb forward tcp:28080 tcp:28080）

协议见 SyncProtocol.java：帧 = [4字节小端长度][payload]，payload[0] 是消息类型。
记录类型：1 打卡 / 2 行程 / 3 投递记录 / 4 求职配置 / 5 简历主稿。

用法：
  python tools/sync_peer.py server 28080
  python tools/sync_peer.py client 28080 10.0.2.2
"""

import json
import socket
import struct
import sys
import time

MSG_HELLO = 0x01
MSG_WELCOME = 0x02
MSG_SYNC_DATA = 0x03
MSG_SYNC_RESULT = 0x04
MSG_PING = 0x05
MSG_PONG = 0x06
MSG_DISCONNECT = 0x07
MSG_REQUEST_RECORDS = 0x08
MSG_RECORDS_DATA = 0x09
MSG_PUSH_RECORDS = 0x0A
MSG_RECORDS_RESULT = 0x0B

RECORD_CHECKIN = 1
RECORD_TRIP = 2
RECORD_JD_RECORDS = 3
RECORD_JD_CONFIG = 4
RECORD_JD_RESUME = 5

ALL_RECORD_TYPES = (RECORD_CHECKIN, RECORD_TRIP, RECORD_JD_RECORDS, RECORD_JD_CONFIG, RECORD_JD_RESUME)

NAMES = {
    MSG_HELLO: "HELLO", MSG_WELCOME: "WELCOME", MSG_SYNC_DATA: "SYNC_DATA",
    MSG_SYNC_RESULT: "SYNC_RESULT", MSG_PING: "PING", MSG_PONG: "PONG",
    MSG_DISCONNECT: "DISCONNECT", MSG_REQUEST_RECORDS: "REQUEST_RECORDS",
    MSG_RECORDS_DATA: "RECORDS_DATA", MSG_PUSH_RECORDS: "PUSH_RECORDS",
    MSG_RECORDS_RESULT: "RECORDS_RESULT",
}

TYPE_NAMES = {
    RECORD_CHECKIN: "打卡", RECORD_TRIP: "行程", RECORD_JD_RECORDS: "投递记录",
    RECORD_JD_CONFIG: "求职配置", RECORD_JD_RESUME: "简历主稿",
}


# TCP 读可能短于请求长度，必须循环读满，否则帧解析会错位。
def recv_exact(sock, n):
    """从 socket 读取指定长度的数据，短读时继续等待。"""
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


# 帧格式：4 字节小端长度 + UTF-8 JSON 负载。
def send_frame(sock, payload):
    """向 socket 发送一帧带长度前缀的数据。"""
    sock.sendall(struct.pack("<i", len(payload)) + payload)


def read_frame(sock):
    """从 socket 读取一帧带长度前缀的数据。"""
    head = recv_exact(sock, 4)
    if not head:
        return None
    (length,) = struct.unpack("<i", head)
    if length <= 0 or length > 100 * 1024 * 1024:
        return None
    return recv_exact(sock, length)


def read_short_string(body, offset):
    """从字节流读取以 16 位长度开头的字符串。"""
    (n,) = struct.unpack("<H", body[offset:offset + 2])
    return body[offset + 2:offset + 2 + n].decode("utf-8")


def read_sized_string(body, offset):
    """从字节流读取以 32 位长度开头的字符串。"""
    (n,) = struct.unpack("<i", body[offset:offset + 4])
    return body[offset + 4:offset + 4 + n].decode("utf-8")


def hello(name):
    """构造同步协议的握手消息。"""
    raw = name.encode("utf-8")
    return bytes([MSG_HELLO]) + struct.pack("<H", len(raw)) + raw


def welcome(name):
    """构造同步协议的握手响应消息。"""
    raw = name.encode("utf-8")
    return bytes([MSG_WELCOME]) + struct.pack("<H", len(raw)) + raw


def request_records(record_type):
    """构造请求指定类型记录的消息。"""
    return bytes([MSG_REQUEST_RECORDS, record_type])


def push_records(record_type, obj):
    """构造推送记录消息。"""
    raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
    return bytes([MSG_PUSH_RECORDS, record_type]) + struct.pack("<i", len(raw)) + raw


def records_data(record_type, obj):
    """构造记录数据消息。"""
    raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
    return bytes([MSG_RECORDS_DATA, record_type]) + struct.pack("<i", len(raw)) + raw


def records_result(record_type, ok, msg):
    """构造记录处理结果消息。"""
    raw = msg.encode("utf-8")
    return bytes([MSG_RECORDS_RESULT, record_type, 1 if ok else 0]) + struct.pack("<H", len(raw)) + raw


def describe(payload):
    """把同步协议消息翻译成可读文本，便于日志排查。"""
    t = payload[0]
    name = NAMES.get(t, "0x%02x" % t)
    extra = ""
    if t == MSG_WELCOME:
        extra = read_short_string(payload, 1)
    elif t == MSG_REQUEST_RECORDS:
        extra = "type=%d(%s)" % (payload[1], TYPE_NAMES.get(payload[1], "?"))
    elif t in (MSG_PUSH_RECORDS, MSG_RECORDS_DATA):
        text = read_sized_string(payload, 2)
        obj = json.loads(text)
        if isinstance(obj, dict) and "count" in obj:
            detail = "count=%s" % obj["count"]
        else:
            detail = "%d bytes" % len(text)
        extra = "type=%d(%s) %s" % (payload[1], TYPE_NAMES.get(payload[1], "?"), detail)
    elif t == MSG_RECORDS_RESULT:
        extra = "type=%d ok=%d msg=%s" % (payload[1], payload[2], read_short_string(payload, 3))
    return name, extra


# ==================== 假数据 ====================
# 字段名必须和 recordToJson() 一致：行程是 start / end / timestamp / timeMinutes / transfers，
# 用 startStation 这种想当然的键会让手机端走 getString 抛异常 → 「行程记录JSON解析失败」。

def fake_checkins():
    """生成用于多端同步联调的模拟打卡数据。"""
    now = int(time.time() * 1000)
    return {
        "count": 2,
        "records": [
            {"city": "深圳", "station": "Python测试站A", "timestamp": now - 100000,
             "longitude": 114.05, "latitude": 22.55, "distance": 0, "note": "来自 Python 模拟端",
             "essay": "", "date": "2026-12-03", "images": []},
            {"city": "深圳", "station": "Python测试站B", "timestamp": now - 50000,
             "longitude": 114.06, "latitude": 22.56, "distance": 0, "note": "来自 Python 模拟端",
             "essay": "", "date": "2026-12-03", "images": []},
        ],
    }


def fake_trips():
    """生成用于多端同步联调的模拟行程数据。"""
    now = int(time.time() * 1000)
    return {
        "count": 1,
        "records": [
            {"city": "深圳", "start": "Python起点", "end": "Python终点",
             "timestamp": now - 200000, "distanceKm": 7.4, "transfers": 1,
             "fare": 4.0, "timeMinutes": 18.0, "mode": "METRO",
             "specialMoney": 0, "stationCount": 6,
             "stations": ["Python起点", "Python终点"],
             "pathNodes": ["Python起点", "Python终点"], "segments": []}
        ],
    }


def fake_jd_records():
    """投递记录按 id + updatedAt 合并，所以这里给一个固定 id，方便验证「更新」而不是「重复」。"""
    now = int(time.time() * 1000)
    return {
        "count": 1,
        "records": [
            {"id": "python-peer-0001", "createdAt": now - 3600_000, "updatedAt": now - 60_000,
             "fields": {"company": "Python 模拟公司", "title": "地铁数据分析", "city": "深圳",
                        "district": "南山区", "salary": "20-30K"},
             "source": "text", "rawText": "来自 Python 模拟端的 JD",
             "mode": "METRO", "scoreTotal": 61.5, "scoreMax": 90.0, "tier": "合适",
             "verdict": "通勤 32 分钟，技能对得上", "commuteMinutes": 32.0,
             "commuteText": "32 分钟", "matchScore": 78, "status": "已投"},
        ],
    }


def fake_jd_config():
    # 五份配置以文本形式装在同一个 JSON 里，键名与 JdSync 的 CONFIG_FILES 对应
    """生成模拟的配置记录。"""
    return {
        "profile": json.dumps({"name": "Python模拟用户", "city": "深圳"}, ensure_ascii=False),
        "ai": json.dumps({"baseUrl": "https://api.deepseek.com", "model": "deepseek-flash",
                          "temperature": 0.7, "maxOutputTokens": 4096}, ensure_ascii=False),
        "scoring": "",
        "rules": "",
        "templates": "",
    }


def fake_jd_resume():
    """生成模拟的简历记录。"""
    return {"custom": True, "md": "# Python 模拟简历\n\n这条来自 Python 模拟端，用来验证简历主稿同步。"}


def fake_for(record_type):
    """按记录类型选择对应的模拟数据构造函数。"""
    return {
        RECORD_CHECKIN: fake_checkins,
        RECORD_TRIP: fake_trips,
        RECORD_JD_RECORDS: fake_jd_records,
        RECORD_JD_CONFIG: fake_jd_config,
        RECORD_JD_RESUME: fake_jd_resume,
    }[record_type]()


# ==================== 两种角色 ====================

def run_client(host, port):
    """手机开「开始接收」，本脚本作为对端连过去。"""
    sock = socket.create_connection((host, port), timeout=10)
    print("[client] 已连接 %s:%d" % (host, port))
    send_frame(sock, hello("Python-Peer"))

    deadline = time.time() + 20
    while time.time() < deadline:
        try:
            payload = read_frame(sock)
        except socket.timeout:
            print("[client] 对端没有更多消息了（正常，连接会保持）")
            break
        if not payload:
            print("[client] 对端关闭")
            break
        name, extra = describe(payload)
        print("[client] <- %s %s" % (name, extra))

        if payload[0] == MSG_REQUEST_RECORDS:
            kind = payload[1]
            try:
                obj = fake_for(kind)
            except KeyError:
                print("[client] 不认识的记录类型 %d，跳过" % kind)
                continue
            send_frame(sock, records_data(kind, obj))
            print("[client] -> RECORDS_DATA type=%d(%s)" % (kind, TYPE_NAMES[kind]))
        elif payload[0] == MSG_PING:
            send_frame(sock, bytes([MSG_PONG]))
    sock.close()


def run_server(port):
    """本脚本当服务端，手机用「多端同步 → 连接」连过来。"""
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", port))
    srv.listen(1)
    print("[server] 监听 0.0.0.0:%d，等手机连…" % port)
    conn, addr = srv.accept()
    print("[server] 手机已连接 %s:%d" % addr)

    send_frame(conn, welcome("Python模拟端"))
    payload = read_frame(conn)
    if payload:
        name, extra = describe(payload)
        print("[server] <- %s %s" % (name, extra))

    # 五类记录：先推自己的假数据，再请求手机的全部记录
    for kind in ALL_RECORD_TYPES:
        send_frame(conn, push_records(kind, fake_for(kind)))
    for kind in ALL_RECORD_TYPES:
        send_frame(conn, request_records(kind))
    print("[server] -> 已推送五类假记录并请求手机记录")

    conn.settimeout(20)
    deadline = time.time() + 25
    while time.time() < deadline:
        try:
            payload = read_frame(conn)
        except socket.timeout:
            print("[server] 等待超时")
            break
        if not payload:
            print("[server] 手机断开")
            break
        name, extra = describe(payload)
        print("[server] <- %s %s" % (name, extra))
        if payload[0] in (MSG_RECORDS_DATA, MSG_PUSH_RECORDS):
            text = read_sized_string(payload, 2)
            print("         json 前 200 字: %s" % text[:200])
    conn.close()
    srv.close()


if __name__ == "__main__":
    role = sys.argv[1] if len(sys.argv) > 1 else "server"
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 28080
    if role == "client":
        host = sys.argv[3] if len(sys.argv) > 3 else "10.0.2.2"
        run_client(host, port)
    else:
        run_server(port)
