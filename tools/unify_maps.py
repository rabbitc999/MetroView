#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把内置的四张地铁地图（北京/上海/广州/深圳）统一成同一套 JSON 结构，并补齐
运营公司、首末班运营时间，规范化拥挤度/行车间隔规则。

背景：四份数据原本来自两条不同的生成链——
  * 北京/上海/广州：MetroLang 编译器早期输出（periods 嵌套规则、根级 special_line_rules、
    days 用 3 字母小写、没有 open_times / operator_companies）；
  * 深圳：后期优化过的扁平规则（flat headway/crowd、price.specialLines、days 用英文全名、
    有 open_times / operator_companies / zones 等字段）。
两种写法解析层都兼容，但同名字段存两处、星期写法不一致，导致部分数据实际不生效
（如北上广的拥挤度/行车间隔因 days 写成 "mon" 而永不命中，特殊线路票价因
specialLineRules 未进缓存而不生效）。

本脚本做的是「结构统一 + 数据补齐」，不改任何线路走向/站点/里程：
  1. 根级键集合与顺序四城完全一致；
  2. operation_params / price / transfer_types / operator_companies / open_times 四城齐全；
  3. headway_rules / crowd_rules 统一成 {id, periods[]} 嵌套结构，days 统一为
     ["mon","tue","wed","thu","fri","sat","sun"] 里的 3 字母小写；
  4. 根级 special_line_rules 统一并入 price.specialLines（根级保留空数组占位）；
  5. 深圳补 direction.id（拥挤度规则按方向 id 索引），四城 direction 字段集一致；
  6. 缺拥挤规则的方向按「同线对向继承」补齐；整线无规则的机场/磁浮/浦江等低客流专线
     保持无规则（运行时按 1.0 平峰处理）。

数据来源：各市地铁官网/本地宝首末班车时刻表（2026 年版）、各运营公司官网。
脚本幂等：重复执行结果完全一致。

用法：
    python tools/unify_maps.py [--check]
"""

from __future__ import annotations

import argparse
import io
import json
import math
import os
import sys

MAP_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..",
                       "map", "json")

AUTHOR = "小兔糖糖_OvO"
VERSION = "V1.0"
UPDATE_DATE = "2026-12-01"

WEEKDAY = ["mon", "tue", "wed", "thu", "fri"]
WEEKEND = ["sat", "sun"]
ALL_DAYS = WEEKDAY + WEEKEND

# ---------------------------------------------------------------------------
# 运营公司（官网公示的运营分工）
# ---------------------------------------------------------------------------

OPERATORS = {
    "北京": [
        {
            "Id": "BJSUBWAY",
            "Name": "北京市地铁运营有限公司",
            "ShortName": "北京地铁",
            "EnName": "Beijing Subway",
            "Country": "中国",
            "City": "北京",
            "Founded": 2002,
            "Website": "https://www.bjsubway.com",
            "Hotline": "010-96165",
            "Description": "北京市城市轨道交通主要运营主体，负责1号线（含八通线）、2、3、5、6、7、8、9、10、11、12、13、15、18号线及亦庄线、房山线、昌平线、S1线的运营。",
            "LogoBase64": None,
            "Lines": ["B1", "B2", "B3", "B5", "B6", "B7", "B8", "B9", "B10", "B11",
                      "B12", "B13", "B15", "B18", "CP", "FS", "S1", "YZ",
                      # 规划线（2026-12 补登记，否则 unify 的「未分配运营公司」检查不过）
                      "B28", "M101"],
        },
        {
            "Id": "MTR_BJ",
            "Name": "北京京港地铁有限公司",
            "ShortName": "京港地铁",
            "EnName": "Beijing MTR Corporation",
            "Country": "中国",
            "City": "北京",
            "Founded": 2006,
            "Website": "https://www.mtr.bj.cn",
            "Hotline": None,
            "Description": "以PPP模式运营4号线（含大兴线）、14号线、16号线、17号线。",
            "LogoBase64": None,
            "Lines": ["B4", "B14", "B16", "B17"],
        },
        {
            "Id": "BJO",
            "Name": "北京市轨道交通运营管理有限公司",
            "ShortName": "京投轨道运营",
            "EnName": "Beijing Infrastructure Operation",
            "Country": "中国",
            "City": "北京",
            "Founded": None,
            "Website": None,
            "Hotline": "010-96123",
            "Description": "负责19号线、22号线（平谷线）、燕房线、大兴机场线的运营。",
            "LogoBase64": None,
            "Lines": ["B19", "B22", "YF", "DXJ"],
        },
        {
            "Id": "JCS",
            "Name": "北京京城地铁有限公司",
            "ShortName": "京城地铁",
            "EnName": "Beijing Capital Metro",
            "Country": "中国",
            "City": "北京",
            "Founded": None,
            "Website": None,
            "Hotline": None,
            "Description": "负责首都机场线的运营。",
            "LogoBase64": None,
            "Lines": ["SD"],
        },
        {
            "Id": "BJTRAM",
            "Name": "北京公交集团有轨电车有限公司",
            "ShortName": "北京公交有轨电车",
            "EnName": "Beijing Public Tram",
            "Country": "中国",
            "City": "北京",
            "Founded": 2017,
            "Website": None,
            "Hotline": "010-96165",
            "Description": "负责北京现代有轨电车西郊线的运营。",
            "LogoBase64": None,
            "Lines": ["XJ"],
        },
        {
            "Id": "YZTRAM",
            "Name": "北京亦庄公交有轨电车有限责任公司",
            "ShortName": "亦庄有轨电车",
            "EnName": "Yizhuang Tram",
            "Country": "中国",
            "City": "北京",
            "Founded": 2020,
            "Website": None,
            "Hotline": "010-96165",
            "Description": "负责亦庄新城现代有轨电车T1线的运营。",
            "LogoBase64": None,
            "Lines": ["YT1"],
        },
        {
            "Id": "CR_BJ",
            "Name": "中国铁路北京局集团有限公司",
            "ShortName": "北京局集团",
            "EnName": "China Railway Beijing Group",
            "Country": "中国",
            "City": "北京",
            "Founded": 2017,
            "Website": "https://www.12306.cn",
            "Hotline": "12306",
            "Description": "负责北京市郊铁路 S2 线、城市副中心线、怀柔—密云线、通密线，以及京雄城际 R1 的运营。",
            "LogoBase64": None,
            "Lines": ["S2", "FZX", "HMX", "TMX", "R1"],
        },
    ],
    "上海": [
        {
            "Id": "SHM1",
            "Name": "上海地铁第一运营有限公司",
            "ShortName": "上海地铁第一运营",
            "EnName": "Shanghai Metro No.1 Operation",
            "Country": "中国",
            "City": "上海",
            "Founded": 2009,
            "Website": "https://www.shmetro.com",
            "Hotline": "021-63189188",
            "Description": "负责1号线、5号线、9号线、10号线的运营。",
            "LogoBase64": None,
            "Lines": ["S1", "S5", "S9", "S10"],
        },
        {
            "Id": "SHM2",
            "Name": "上海地铁第二运营有限公司",
            "ShortName": "上海地铁第二运营",
            "EnName": "Shanghai Metro No.2 Operation",
            "Country": "中国",
            "City": "上海",
            "Founded": 2009,
            "Website": "https://www.shmetro.com",
            "Hotline": "021-63189188",
            "Description": "负责2号线、11号线、13号线、17号线的运营。",
            "LogoBase64": None,
            "Lines": ["S2", "S11", "S13", "S17"],
        },
        {
            "Id": "SHM3",
            "Name": "上海地铁第三运营有限公司",
            "ShortName": "上海地铁第三运营",
            "EnName": "Shanghai Metro No.3 Operation",
            "Country": "中国",
            "City": "上海",
            "Founded": 2009,
            "Website": "https://www.shmetro.com",
            "Hotline": "021-26031000",
            "Description": "负责3号线、4号线、7号线、15号线的运营。",
            "LogoBase64": None,
            "Lines": ["S3", "S4", "S7", "S15"],
        },
        {
            "Id": "SHM4",
            "Name": "上海地铁第四运营有限公司",
            "ShortName": "上海地铁第四运营",
            "EnName": "Shanghai Metro No.4 Operation",
            "Country": "中国",
            "City": "上海",
            "Founded": 2009,
            "Website": "https://www.shmetro.com",
            "Hotline": "021-63189188",
            "Description": "负责6号线、8号线、12号线、14号线的运营。",
            "LogoBase64": None,
            "Lines": ["S6", "S8", "S12", "S14"],
        },
        {
            "Id": "SMCF",
            "Name": "上海磁浮交通发展有限公司",
            "ShortName": "上海磁浮",
            "EnName": "Shanghai Maglev Transportation Development",
            "Country": "中国",
            "City": "上海",
            "Founded": 2000,
            "Website": "https://www.smtdc.com",
            "Hotline": None,
            "Description": "负责磁浮线、16号线、18号线的运营。",
            "LogoBase64": None,
            "Lines": ["CF", "S16", "S18"],
        },
        {
            "Id": "SHK",
            "Name": "上海申凯公共交通运营管理有限公司",
            "ShortName": "申凯公交",
            "EnName": "Shanghai Shenkai Public Transport",
            "Country": "中国",
            "City": "上海",
            "Founded": None,
            "Website": None,
            "Hotline": None,
            "Description": "负责浦江线（胶轮自动导向系统）的运营。",
            "LogoBase64": None,
            "Lines": ["PJX"],
        },
        {
            "Id": "SHRT",
            "Name": "上海市域铁路运营有限公司",
            "ShortName": "上海域铁",
            "EnName": "Shanghai Suburban Railway Operation",
            "Country": "中国",
            "City": "上海",
            "Founded": None,
            "Website": None,
            "Hotline": None,
            "Description": "负责市域机场线（机场联络线）的运营。",
            "LogoBase64": None,
            "Lines": ["SYJ"],
        },
        {
            "Id": "SJT",
            "Name": "中车智能交通运营管理有限公司",
            "ShortName": "松江有轨电车",
            "EnName": "CRRC Smart Transport",
            "Country": "中国",
            "City": "上海",
            "Founded": 2018,
            "Website": None,
            "Hotline": None,
            "Description": "负责松江有轨电车T1线、T2线的运营（2024-04 起接替原运营方）。",
            "LogoBase64": None,
            "Lines": ["SJT1", "SJT2"],
        },
        {
            "Id": "SHMETRO",
            "Name": "上海申通地铁集团有限公司",
            "ShortName": "申通地铁",
            "EnName": "Shanghai Shentong Metro Group",
            "Country": "中国",
            "City": "上海",
            "Founded": 2000,
            "Website": "https://www.shmetro.com",
            "Hotline": "021-64370000",
            "Description": "上海轨道交通的母公司；规划中的19、20、21、22（崇明线）、23号线由集团统一建设、后续分配运营。",
            "LogoBase64": None,
            "Lines": ["S19", "S20", "S21", "S22", "S23"],
        },
        {
            "Id": "CR_SH",
            "Name": "中国铁路上海局集团有限公司",
            "ShortName": "上海局集团",
            "EnName": "China Railway Shanghai Group",
            "Country": "中国",
            "City": "上海",
            "Founded": 2017,
            "Website": "https://www.12306.cn",
            "Hotline": "12306",
            "Description": "负责金山铁路（上海南—金山卫）的运营。",
            "LogoBase64": None,
            "Lines": ["JSR"],
        },
    ],
    "徐州": [
        {
            "Id": "XZDT",
            "Name": "徐州地铁运营有限公司",
            "ShortName": "徐州地铁",
            "EnName": "Xuzhou Metro Operation",
            "Country": "中国",
            "City": "徐州",
            "Founded": 2016,
            "Website": "https://www.xzdtjt.com",
            "Hotline": None,
            "Description": "负责徐州地铁 1、2、3、6 号线的运营。",
            "LogoBase64": None,
            "Lines": ["XZ1", "XZ2", "XZ3", "XZ6"],
        },
    ],
    "南京": [
        {
            "Id": "NJM1",
            "Name": "南京地铁集团有限公司",
            "ShortName": "南京地铁",
            "EnName": "Nanjing Metro Group",
            "Country": "中国",
            "City": "南京",
            "Founded": 2012,
            "Website": "https://www.njmetro.com.cn",
            "Hotline": "025-51899999",
            "Description": "负责南京地铁 1、2、3、4、5、6、7、10 号线及 S1、S2、S3、S6、S7、S8、S9 号线的运营。",
            "LogoBase64": None,
            "Lines": ["NJ1", "NJ2", "NJ3", "NJ4", "NJ5", "NJ6", "NJ7", "NJ10",
                      "NJS1", "NJS2", "NJS3", "NJS6", "NJS7", "NJS8", "NJS9"],
        },
    ],
    "成都": [
        {
            "Id": "CDDT",
            "Name": "成都轨道交通集团有限公司",
            "ShortName": "成都地铁",
            "EnName": "Chengdu Rail Transit Group",
            "Country": "中国",
            "City": "成都",
            "Founded": 2004,
            "Website": "https://www.chengdurail.com",
            "Hotline": "028-61638000",
            "Description": "负责成都地铁 1、2、3、4、5、6、7、8、9、10、13、17、18、19、27、30 号线及 S3 资阳线的运营。",
            "LogoBase64": None,
            "Lines": ["CD1", "CD2", "CD3", "CD4", "CD5", "CD6", "CD7", "CD8", "CD9",
                      "CD10", "CD13", "CD17", "CD18", "CD19", "CD27", "CD30", "CDS3"],
        },
    ],
    "重庆": [
        {
            "Id": "CQRT",
            "Name": "重庆市轨道交通（集团）有限公司",
            "ShortName": "重庆轨道",
            "EnName": "Chongqing Rail Transit",
            "Country": "中国",
            "City": "重庆",
            "Founded": 1992,
            "Website": "https://www.cqmetro.cn",
            "Hotline": "023-68002222",
            "Description": "负责重庆轨道交通 1、2、3、4、5、6、9、10、15、18 号线、环线及江跳线、璧铜线的运营。",
            "LogoBase64": None,
            "Lines": ["CQ1", "CQ2", "CQ3", "CQ4", "CQ5", "CQ6", "CQ9", "CQ10",
                      "CQ15", "CQ18", "CQHB", "CQJT", "CQBT"],
        },
    ],
    "郑州": [
        {
            "Id": "ZZM",
            "Name": "郑州地铁集团有限公司",
            "ShortName": "郑州地铁",
            "EnName": "Zhengzhou Metro Group",
            "Country": "中国",
            "City": "郑州",
            "Founded": 2000,
            "Website": "https://www.zzmetro.cn",
            "Hotline": "0371-55166166",
            "Description": "负责郑州地铁 1、2、3、4、5、6、7、8、10、12、14 号线及城郊线的运营。",
            "LogoBase64": None,
            "Lines": ["ZZ1", "ZZ2", "ZZ3", "ZZ4", "ZZ5", "ZZ6", "ZZ7", "ZZ8",
                      "ZZ9", "ZZ10", "ZZ12", "ZZ14"],
        },
        {
            "Id": "ZZXG",
            "Name": "河南郑许轨道交通有限公司",
            "ShortName": "郑许轨道",
            "EnName": "Henan Zhengxu Rail Transit",
            "Country": "中国",
            "City": "郑州",
            "Founded": 2020,
            "Website": None,
            "Hotline": "0371-55166166",
            "Description": "负责郑许市域铁路（郑许线）的运营，与郑州地铁线网同网计价。",
            "LogoBase64": None,
            "Lines": ["ZZX"],
        },
    ],
    "天津": [
        {
            "Id": "TJM",
            "Name": "天津市轨道交通集团有限公司",
            "ShortName": "天津地铁",
            "EnName": "Tianjin Rail Transit Group",
            "Country": "中国",
            "City": "天津",
            "Founded": 2000,
            "Website": "https://www.tjgdjt.com",
            "Hotline": "022-96596",
            "Description": "负责天津轨道交通 1、2、3、4、5、6、7、8、9、10、11 号线及 Z4 线、津静线的运营。",
            "LogoBase64": None,
            "Lines": ["TJ1", "TJ2", "TJ3", "TJ4", "TJ5", "TJ6", "TJ7", "TJ8",
                      "TJ9", "TJ10", "TJ11", "TJZ4", "TJJJ"],
        },
    ],
    "苏州": [
        {
            "Id": "SZG",
            "Name": "苏州市轨道交通集团有限公司",
            "ShortName": "苏州地铁",
            "EnName": "Suzhou Rail Transit Group",
            "Country": "中国",
            "City": "苏州",
            "Founded": 2002,
            "Website": "http://www.sz-mtr.com",
            "Hotline": "0512-69899000",
            "Description": "负责苏州轨道交通 1、2、3、4、5、6、7、8、11 号线的运营。",
            "LogoBase64": None,
            "Lines": ["SZ1", "SZ2", "SZ3", "SZ4", "SZ5", "SZ6", "SZ7", "SZ8", "SZ11"],
        },
    ],
    "广州": [
        {
            "Id": "GZMT",
            "Name": "广州地铁集团有限公司",
            "ShortName": "广州地铁",
            "EnName": "Guangzhou Metro Group",
            "Country": "中国",
            "City": "广州",
            "Founded": 1992,
            "Website": "https://www.gzmtr.com",
            "Hotline": "020-96891",
            "Description": "负责广州市轨道交通1—14号线、18号线、21号线、22号线、24号线、28号线（佛穗莞城际，规划）、广佛线（广州段）及APM线的运营。",
            "LogoBase64": None,
            "Lines": ["G1", "G2", "G3", "G4", "G5", "G6", "G7", "G8", "G9", "G10",
                      "G11", "G12", "G13", "G14", "G18", "G21", "G22", "G24",
                      "GF", "APM"],
        },
        {
            "Id": "FSMT",
            "Name": "佛山市地铁集团有限公司",
            "ShortName": "佛山地铁",
            "EnName": "Foshan Metro Group",
            "Country": "中国",
            "City": "佛山",
            "Founded": None,
            "Website": None,
            "Hotline": None,
            "Description": "负责佛山地铁2号线、3号线运营，4号线、11号线在建。",
            "LogoBase64": None,
            "Lines": ["F2", "F3", "F4", "F11"],
        },
        {
            "Id": "GZTRAM",
            "Name": "广州有轨电车有限责任公司",
            "ShortName": "广州有轨电车",
            "EnName": "Guangzhou Trams",
            "Country": "中国",
            "City": "广州",
            "Founded": 2013,
            "Website": "https://tram.gzmtr.com",
            "Hotline": "020-66672800",
            "Description": "广州地铁全资子公司，负责海珠有轨电车1号线、黄埔有轨电车1/2号线的运营。",
            "LogoBase64": None,
            "Lines": ["THZ1", "THP1", "THP2"],
        },

        {
            "Id": "GZCJ",
            "Name": "广东城际铁路运营有限公司",
            "ShortName": "广东城际",
            "EnName": "Guangdong Intercity Railway",
            "Country": "中国",
            "City": "广州",
            "Founded": 2019,
            "Website": "https://www.gdcj.com",
            "Hotline": "12306",
            "Description": "负责广州东环、穗深、广清、广佛肇、佛莞、广佛西环等城际线路的运营。",
            "LogoBase64": None,
            "Lines": [],
        },
        {
            "Id": "FSGM",
            "Name": "佛山市高明区现代有轨电车有限公司",
            "ShortName": "高明有轨",
            "EnName": "Gaoming Tram",
            "Country": "中国",
            "City": "佛山",
            "Founded": 2019,
            "Website": "https://www.foshan.gov.cn",
            "Hotline": "0757-12345",
            "Description": "运营高明区现代有轨电车示范线（氢能源有轨电车，沧江路—智湖）。",
            "LogoBase64": None,
            "Lines": ["TGM1", "NH1"],
        },
    ],
    "深圳": [
        {
            "Id": "SZMC",
            "Name": "深圳市地铁集团有限公司",
            "ShortName": "深圳地铁",
            "EnName": "Shenzhen Metro",
            "Country": "中国",
            "City": "深圳",
            "Founded": 1998,
            "Website": "https://www.szmc.net",
            "Hotline": "0755-88960600",
            "Description": "深圳市城市轨道交通主要运营主体，负责1、2、3、5、6、7、9、10、11、12、13、14、16、20号线及6号线支线运营；15、17、19、22、25、27、29、32号线为规划线，由集团统一建设。",
            "LogoBase64": None,
            "Lines": ["SZ1", "SZ2_8", "SZ3", "SZ5", "SZ6", "SZ6_Z", "SZ7", "SZ9",
                      "SZ10", "SZ11", "SZ12", "SZ13", "SZ14", "SZ16", "SZ20",
                      "SZ15", "SZ17", "SZ19", "SZ22", "SZ25", "SZ27", "SZ29", "SZ32"],
        },

        {
            "Id": "GDCJ_SZ",
            "Name": "广东城际铁路运营有限公司",
            "ShortName": "广东城际",
            "EnName": "Guangdong Intercity Railway",
            "Country": "中国",
            "City": "深圳",
            "Founded": 2019,
            "Website": "https://www.gdcj.com",
            "Hotline": "12306",
            "Description": "负责穗深城际、深大城际、深惠城际、深广中轴城际等线路的运营。",
            "LogoBase64": None,
            "Lines": [],
        },        {
            "Id": "MTR_SZ",
            "Name": "港铁轨道交通（深圳）有限公司",
            "ShortName": "港铁（深圳）",
            "EnName": "MTR Shenzhen",
            "Country": "中国",
            "City": "深圳",
            "Founded": 2004,
            "Website": "https://www.mtrsz.com.cn",
            "Hotline": "0755-29276688",
            "Description": "以特许经营方式运营深圳地铁4号线。",
            "LogoBase64": None,
            "Lines": ["SZ4"],
        },
        {
            "Id": "SZTRAM",
            "Name": "深圳市现代有轨电车有限公司",
            "ShortName": "深圳有轨电车",
            "EnName": "Shenzhen Modern Tram",
            "Country": "中国",
            "City": "深圳",
            "Founded": 2017,
            "Website": None,
            "Hotline": "0755-21039090",
            "Description": "负责龙华现代有轨电车示范线的运营。",
            "LogoBase64": None,
            "Lines": ["LH"],
        },
        {
            "Id": "SZEAST",
            "Name": "深圳市东部城市轨道交通投资建设有限公司",
            "ShortName": "东部城轨",
            "EnName": "Shenzhen Eastern Urban Rail",
            "Country": "中国",
            "City": "深圳",
            "Founded": 2019,
            "Website": None,
            "Hotline": None,
            "Description": "坪山区属国企，负责坪山云巴1号线的建设与运营。",
            "LogoBase64": None,
            "Lines": ["SZYB1"],
        },
        {
            "Id": "DGJT",
            "Name": "东莞轨道公交集团有限公司",
            "ShortName": "东莞轨道",
            "EnName": "Dongguan Rail Transit",
            "Country": "中国",
            "City": "东莞",
            "Founded": 2009,
            "Website": "https://www.dgjtjt.com.cn",
            "Hotline": None,
            "Description": "负责东莞轨道交通1号线、2号线的建设与运营（2026-06 由东莞市轨道交通有限公司更名成立）。",
            "LogoBase64": None,
            "Lines": ["DG1", "DG2"],
        },
        
    ],
}

# ---------------------------------------------------------------------------
# 首末班运营时间（各市 2026 年公示时刻表，取全线两端首班最早 / 末班最晚）
# ---------------------------------------------------------------------------

OPEN_TIMES = {
    "北京": {
        "B1": ("05:09", "22:55"), "B2": ("05:35", "23:00"), "B3": ("05:05", "23:25"),
        "B4": ("04:58", "22:45"), "B5": ("04:59", "23:10"), "B6": ("04:49", "22:48"),
        "B7": ("05:09", "22:59"), "B8": ("05:06", "23:01"), "B9": ("04:59", "23:18"),
        "B10": ("04:51", "23:37"), "B11": ("05:38", "22:28"), "B12": ("05:23", "23:25"),
        "B13": ("05:34", "22:49"), "B14": ("04:55", "22:42"), "B15": ("05:12", "23:14"),
        "B16": ("05:00", "22:39"), "B17": ("05:08", "22:31"), "B18": ("05:29", "22:49"),
        "B19": ("05:30", "23:12"),
        "FS": ("05:03", "23:39"), "SD": ("05:28", "23:16"), "CP": ("05:19", "23:41"),
        "YZ": ("05:19", "23:19"), "YF": ("05:05", "22:55"), "DXJ": ("05:30", "23:00"),
        "S1": ("05:24", "23:32"),
        "XJ": ("05:25", "23:37"), "YT1": ("06:00", "22:55"),
        "_global": ("05:00", "23:30"),
    },
    "上海": {
        "S1": ("05:30", "23:34"), "S2": ("05:25", "22:30"), "S3": ("05:20", "22:40"),
        "S4": ("05:25", "22:35"), "S5": ("05:28", "22:40"), "S6": ("05:30", "22:30"),
        "S7": ("05:30", "22:30"), "S8": ("06:35", "23:36"), "S9": ("05:30", "22:30"),
        "S10": ("05:25", "22:30"), "S11": ("05:36", "22:30"), "S12": ("05:30", "22:30"),
        "S13": ("05:30", "22:30"), "S14": ("05:30", "22:30"), "S15": ("05:30", "22:30"),
        "S16": ("05:50", "22:30"), "S17": ("05:30", "23:00"), "S18": ("05:30", "22:30"),
        "CF": ("06:45", "21:42"), "PJX": ("05:10", "22:30"), "SYJ": ("05:45", "22:15"),
        "SJT1": ("06:00", "22:30"), "SJT2": ("06:00", "22:30"),
        "_global": ("05:30", "22:30"),
    },
    "徐州": {
        "XZ1": ("06:00", "22:30"), "XZ2": ("06:00", "22:30"),
        "XZ3": ("06:00", "22:43"), "XZ6": ("06:00", "22:30"),
        "_global": ("06:00", "22:30"),
    },
    "南京": {
        "NJ1": ("05:47", "23:27"), "NJ2": ("06:00", "23:00"),
        "NJ3": ("06:00", "23:00"), "NJ4": ("06:00", "23:00"),
        "NJ5": ("06:00", "23:00"), "NJ6": ("06:00", "23:00"),
        "NJ7": ("06:00", "23:00"), "NJ10": ("06:00", "23:00"),
        "NJS1": ("06:00", "22:30"), "NJS2": ("06:00", "22:00"),
        "NJS3": ("06:00", "22:30"), "NJS6": ("06:00", "22:30"),
        "NJS7": ("06:00", "22:00"), "NJS8": ("06:00", "22:00"),
        "NJS9": ("06:00", "22:00"),
        "_global": ("06:00", "23:00"),
    },
    "成都": {
        "CD1": ("06:10", "22:50"), "CD2": ("06:10", "22:50"),
        "CD3": ("06:10", "22:50"), "CD4": ("06:10", "22:50"),
        "CD5": ("06:10", "22:50"), "CD6": ("06:10", "22:50"),
        "CD7": ("06:10", "22:50"), "CD8": ("06:10", "22:50"),
        "CD9": ("06:10", "22:50"), "CD10": ("06:10", "22:50"),
        "CD13": ("06:10", "23:10"), "CD17": ("06:10", "22:50"),
        "CD18": ("06:10", "22:50"), "CD19": ("06:10", "22:50"),
        "CD27": ("06:10", "22:50"), "CD30": ("06:10", "23:10"),
        "CDS3": ("06:10", "22:50"),
        "_global": ("06:10", "22:50"),
    },
    "重庆": {
        "CQ1": ("06:30", "22:30"), "CQ2": ("06:30", "22:30"),
        "CQ3": ("06:30", "22:30"), "CQ4": ("06:30", "22:30"),
        "CQ5": ("06:30", "22:30"), "CQ6": ("06:30", "22:30"),
        "CQ9": ("06:30", "22:30"), "CQ10": ("06:30", "22:30"),
        "CQ15": ("07:30", "20:30"), "CQ18": ("06:30", "23:00"),
        "CQHB": ("06:30", "23:00"), "CQJT": ("06:30", "22:30"),
        "CQBT": ("06:30", "22:30"),
        "_global": ("06:30", "22:30"),
    },
    "郑州": {
        "ZZ1": ("06:00", "23:00"), "ZZ2": ("06:00", "23:00"),
        "ZZ3": ("06:00", "23:00"), "ZZ4": ("06:00", "23:00"),
        "ZZ5": ("06:00", "23:00"), "ZZ6": ("06:00", "00:03"),
        "ZZ7": ("06:00", "23:00"), "ZZ8": ("06:00", "23:00"),
        "ZZ9": ("06:00", "22:30"), "ZZ10": ("06:00", "23:00"),
        "ZZ12": ("06:00", "23:00"), "ZZ14": ("06:00", "23:00"),
        "ZZX": ("06:00", "22:00"),
        "_global": ("06:00", "23:00"),
    },
    "天津": {
        "TJ1": ("06:00", "22:30"), "TJ2": ("06:00", "22:30"),
        "TJ3": ("06:00", "22:30"), "TJ4": ("06:00", "22:30"),
        "TJ5": ("06:00", "22:30"), "TJ6": ("06:00", "22:30"),
        "TJ7": ("06:00", "22:30"), "TJ8": ("06:00", "22:30"),
        "TJ9": ("06:00", "22:30"), "TJ10": ("06:00", "22:30"),
        "TJ11": ("06:00", "22:55"), "TJZ4": ("06:00", "22:30"),
        "TJJJ": ("06:00", "22:30"),
        "_global": ("06:00", "22:30"),
    },
    "苏州": {
        "SZ1": ("05:40", "22:45"), "SZ2": ("05:40", "22:50"),
        "SZ3": ("05:45", "22:45"), "SZ4": ("05:45", "22:50"),
        "SZ5": ("05:45", "22:45"), "SZ6": ("05:45", "22:45"),
        "SZ7": ("05:45", "22:45"), "SZ8": ("05:45", "22:45"),
        "SZ11": ("05:40", "23:00"),
        "_global": ("06:00", "22:30"),
    },
    "广州": {
        "G1": ("06:00", "23:30"), "G2": ("06:00", "23:35"), "G3": ("06:00", "23:30"),
        "G4": ("06:00", "23:15"), "G5": ("06:00", "23:00"), "G6": ("06:00", "22:50"),
        "G7": ("06:00", "22:45"), "G8": ("06:00", "23:00"), "G9": ("06:00", "23:15"),
        "G10": ("06:00", "23:35"), "G11": ("06:13", "22:24"), "G12": ("06:00", "23:38"),
        "G13": ("06:00", "23:05"), "G14": ("06:00", "22:50"), "G18": ("06:00", "23:15"),
        "G21": ("06:00", "23:05"), "G22": ("06:00", "23:00"),
        "GF": ("06:00", "23:00"), "APM": ("07:00", "23:30"),
        "THZ1": ("07:30", "22:40"), "THP1": ("05:57", "22:30"), "THP2": ("06:00", "22:52"),
        "F2": ("06:00", "23:30"), "F3": ("06:00", "22:50"),
        "_global": ("06:00", "23:00"),
    },
    "深圳": {
        "SZ1": ("06:00", "23:30"), "SZ2_8": ("06:00", "23:00"),
        "SZ3": ("06:00", "23:00"), "SZ4": ("06:00", "23:00"),
        "SZ5": ("06:00", "23:00"), "SZ6": ("06:00", "22:30"),
        "SZ7": ("06:00", "23:00"), "SZ9": ("06:00", "23:00"),
        "SZ10": ("06:00", "23:00"), "SZ11": ("06:00", "23:00"),
        "SZ12": ("06:00", "23:00"), "SZ13": ("06:00", "22:30"),
        "SZ14": ("06:00", "23:00"), "SZ16": ("06:00", "22:30"),
        "SZ20": ("07:00", "22:00"),
        "_global": ("06:00", "23:00"),
    },
}

# 行车间隔整线缺失时的继承来源（同家族线路）
HEADWAY_INHERIT = {"SZ6_Z": "SZ6"}

# 拥挤度整线缺失时的继承来源（同家族线路）
CROWD_INHERIT = {"SZ6_Z": "SZ6"}

# ---------------------------------------------------------------------------
# 结构定义
# ---------------------------------------------------------------------------

ROOT_ORDER = [
    "key_city", "author", "version", "create_date", "update_date", "other_cities",
    "operation_params", "price", "transfer_types", "operator_companies",
    "stations", "lines", "transfers",
    "open_times", "headway_rules", "crowd_rules", "dwell_rules", "speed_limits",
    "special_line_rules", "virtual_transfers",
    "station_modes", "depots", "labels", "zones", "run_time_calibration",
    "basemap", "history",
]

OP_PARAM_DEFAULT = {
    "inner_transfer_time": 300,
    "out_station_transfer_time": 900,
    "dwell_time": 45,
    "entry_time": 120,
    "avg_board_time": 3,
}

PRICE_ORDER = ["currency", "pricingType", "default_fare", "segments",
               "linearExtension", "transferDiscount", "specialLines", "fare_cap"]

LINE_ORDER = ["name", "english_name", "city", "color", "open_year", "maxspeed",
              "formation", "power_kw", "brake", "special", "disabled",
              "pending", "image", "link", "resource_links", "direction"]

DIR_ORDER = ["id", "start", "end", "is_loop", "is_fast", "direction_type",
             "station", "routings", "express_stops", "is_future", "is_future_removed",
             "connect_station", "via_directions"]

STATION_ORDER = ["name", "lon", "lat", "city", "otherNames", "lines"]

TRANSFER_ORDER = ["station", "from", "to", "type", "time"]


def ordered(src: dict, order: list[str], defaults: dict | None = None) -> dict:
    """按 order 输出键，未列出的键按原有顺序附在最后（保留数据不丢字段）。"""
    out = {}
    for key in order:
        if key in src:
            out[key] = src[key]
        elif defaults and key in defaults:
            out[key] = defaults[key]
        else:
            out[key] = None
    for key, value in src.items():
        if key not in out:
            out[key] = value
    return out


def norm_days(days) -> list[str]:
    """星期统一成 3 字母小写（Monday / mon / MON 都归一成 mon）。"""
    if not days:
        return []
    out = []
    for day in days:
        if not isinstance(day, str):
            continue
        abbr = day.strip().lower()[:3]
        if abbr in ALL_DAYS and abbr not in out:
            out.append(abbr)
    return [d for d in ALL_DAYS if d in out]


# ---------------------------------------------------------------------------
# 各模块规范化
# ---------------------------------------------------------------------------

def build_direction_ids(lines: dict, key_city: str) -> dict[str, str]:
    """确保每个方向都有唯一 id，返回 dirKey -> directionId 映射。

    深圳原始数据没有 direction.id，拥挤度规则用「线路|起点|终点」索引；
    补齐 id 之后四城统一用方向 id 索引，解析层只走一条路径。
    """
    used = set()
    for line in lines.values():
        for direction in line.get("direction") or []:
            if direction.get("id"):
                used.add(direction["id"])
    mapping = {}
    for line_id, line in lines.items():
        seq = 0
        for direction in line.get("direction") or []:
            start, end = direction.get("start"), direction.get("end")
            mapping[f"{line_id}|{start}|{end}"] = None  # 占位，下面回填
            if not direction.get("id"):
                while True:
                    candidate = f"{line_id}_{seq}"
                    seq += 1
                    if candidate not in used:
                        direction["id"] = candidate
                        used.add(candidate)
                        break
            mapping[f"{line_id}|{start}|{end}"] = direction["id"]
    return mapping


def norm_lines(lines: dict, key_city: str) -> None:
    """原地统一线路字段的默认取值与类型。"""
    for line in lines.values():
        line.setdefault("city", "")
        line.setdefault("special", False)
        line.setdefault("disabled", False)
        line.setdefault("pending", [])
        line.setdefault("image", None)
        line.setdefault("english_name", None)
        line.setdefault("resource_links", [])
        line.setdefault("formation", None)
        line.setdefault("maxspeed", 0)
        line.setdefault("power_kw", 0)
        line.setdefault("brake", 0)
        line.setdefault("open_year", 0)
        line.setdefault("link", None)
        for direction in line.get("direction") or []:
            direction.setdefault("is_loop", False)
            direction.setdefault("is_fast", False)
            direction.setdefault("direction_type", "")
            direction.setdefault("is_future", False)
            direction.setdefault("is_future_removed", False)
            direction.setdefault("connect_station", None)
            direction.setdefault("via_directions", [])
            direction.setdefault("routings", [])
            direction.setdefault("express_stops", [])
            for station in direction.get("station") or []:
                station.setdefault("next", None)
                station.setdefault("dwell_time", None)


def check_missing_segment_distances(lines: dict) -> None:
    """非终点站的 next 不能漏写：有运行时间或反方向有距离时，漏写会禁行并让正反路径不对称。"""
    problems: list[str] = []
    reverse_by_line: dict[str, dict[tuple, dict]] = {}
    for line_id, line in lines.items():
        reverse_by_line[line_id] = {}
        for direction in line.get("direction") or []:
            names = tuple(s.get("name") for s in direction.get("station") or [])
            reverse_by_line[line_id][names[::-1]] = direction

    for line_id, line in lines.items():
        for direction in line.get("direction") or []:
            stations = direction.get("station") or []
            names = tuple(s.get("name") for s in stations)
            reverse = reverse_by_line[line_id].get(names[::-1])
            reverse_stations = reverse.get("station") or [] if reverse else []
            for i, station in enumerate(stations[:-1]):
                if station.get("next") is not None:
                    continue
                a, b = station.get("name"), stations[i + 1].get("name")
                reverse_has_distance = any(
                    s.get("name") == b and reverse_stations[j + 1].get("name") == a
                    and s.get("next") is not None
                    for j, s in enumerate(reverse_stations[:-1])
                )
                if station.get("run_time_seconds") is not None or reverse_has_distance:
                    problems.append(f"{line_id}/{direction.get('id')}: {a}→{b}")
    if problems:
        raise SystemExit("区间距离 next 漏写：" + ", ".join(problems))


def convert_headway(rules: list[dict]) -> list[dict]:
    """扁平记录 / periods 嵌套 → 统一 periods 嵌套。"""
    grouped: dict[str, list[dict]] = {}
    for rule in rules:
        line_id = rule.get("id") or rule.get("line_id")
        if not line_id:
            continue
        periods = rule.get("periods")
        if periods:
            for period in periods:
                grouped.setdefault(line_id, []).append({
                    "from": period.get("from"),
                    "to": period.get("to"),
                    "seconds": period.get("seconds"),
                    "days": norm_days(period.get("days")),
                })
        else:
            grouped.setdefault(line_id, []).append({
                "from": rule.get("start_time"),
                "to": rule.get("end_time"),
                "seconds": rule.get("interval_seconds"),
                "days": norm_days(rule.get("days")),
            })
    out = []
    for line_id, periods in grouped.items():
        periods = [p for p in periods if p["from"] and p["to"] and p["seconds"]]
        periods.sort(key=lambda p: (p["from"], p["seconds"]))
        out.append({"id": line_id, "periods": periods})
    return out


def convert_crowd(rules: list[dict], dir_key_to_id: dict[str, str]) -> dict[str, list[dict]]:
    """扁平记录 / periods 嵌套 → {方向 id: [时段...]}。"""
    grouped: dict[str, list[dict]] = {}
    for rule in rules:
        raw_id = rule.get("id")
        if raw_id:
            dir_id = dir_key_to_id.get(raw_id, raw_id)
        else:
            dir_key = rule.get("direction_key")
            dir_id = dir_key_to_id.get(dir_key, dir_key)
        if not dir_id:
            continue
        periods = rule.get("periods")
        if periods:
            for period in periods:
                grouped.setdefault(dir_id, []).append({
                    "from": period.get("from"),
                    "to": period.get("to"),
                    "factor": period.get("factor"),
                    "days": norm_days(period.get("days")),
                })
        else:
            grouped.setdefault(dir_id, []).append({
                "from": rule.get("start_time"),
                "to": rule.get("end_time"),
                "factor": rule.get("factor"),
                "days": norm_days(rule.get("days")),
            })
    for dir_id, periods in grouped.items():
        periods = [p for p in periods if p["from"] and p["to"] and p["factor"]]
        periods.sort(key=lambda p: p["from"])
        grouped[dir_id] = periods
    return grouped


def fill_crowd(crowd: dict[str, list[dict]], lines: dict) -> tuple[int, list[str]]:
    """按「同线对向继承」补齐缺失方向的拥挤度规则。

    返回 (补齐数量, 仍无规则的线路名列表)。整线没有任何规则的线路（机场线、
    磁浮线、浦江线这类低客流专线）不臆造数据，运行时按 1.0 平峰处理。
    """
    filled = 0
    no_rule_lines = []
    for line_id, line in lines.items():
        directions = line.get("direction") or []
        dir_ids = [d.get("id") for d in directions]
        have = [d for d in dir_ids if crowd.get(d)]
        if not have:
            no_rule_lines.append(line.get("name") or line_id)
            continue
        for dir_id in dir_ids:
            if crowd.get(dir_id):
                continue
            sibling = choose_sibling(dir_id, directions, crowd)
            if sibling is None:
                continue
            crowd[dir_id] = [dict(period) for period in crowd[sibling]]
            filled += 1
    return filled, no_rule_lines


def choose_sibling(dir_id: str, directions: list[dict], crowd: dict) -> str | None:
    """优先取同线反向方向（起终点互换）的规则，退而取同线任意有规则方向。"""
    target = next((d for d in directions if d.get("id") == dir_id), None)
    if target is None:
        return None
    for direction in directions:
        if direction.get("id") == dir_id:
            continue
        if direction.get("start") == target.get("end") and direction.get("end") == target.get("start"):
            if crowd.get(direction["id"]):
                return direction["id"]
    for direction in directions:
        if direction.get("id") != dir_id and crowd.get(direction["id"]):
            return direction["id"]
    return None


def norm_transfer_types(transfers: list[dict], existing: list[dict] | None) -> list[dict]:
    """保证 transfer_types 覆盖本城 transfers 里出现的所有 type。"""
    names = {
        "SAME": ("同台换乘", 120, "OPERATING", False),
        "HALL": ("站厅换乘", 240, "OPERATING", False),
        "STAIR": ("楼梯换乘", 180, "OPERATING", False),
        "CHANNEL": ("通道换乘", 300, "OPERATING", False),
        "CHANNEL_LONG": ("长通道换乘", 480, "OPERATING", False),
        "OUT": ("出站换乘", 900, "OPERATING", True),
        "OUT_LONG": ("出站长距离换乘", 1200, "OPERATING", True),
        "OPERATING": ("站内换乘", 180, "OPERATING", False),
        "OUT_STATION": ("出站换乘", 600, "OPERATING", True),
        "PENDING": ("暂缓开通换乘", 180, "PENDING", False),
    }
    result = {}
    for item in existing or []:
        if item.get("id"):
            result[item["id"]] = {
                "id": item["id"],
                "name": item.get("name"),
                "time": item.get("time"),
                "status": item.get("status"),
                "security_check": item.get("security_check", False),
            }
    for rule in transfers:
        type_id = rule.get("type")
        if type_id and type_id not in result:
            name, time, status, security = names.get(type_id, (type_id, 180, "OPERATING", False))
            result[type_id] = {"id": type_id, "name": name, "time": time,
                               "status": status, "security_check": security}
    order = {"SAME": 0, "HALL": 1, "STAIR": 2, "CHANNEL": 3, "CHANNEL_LONG": 4,
             "OUT": 5, "OUT_LONG": 6, "OPERATING": 7, "OUT_STATION": 8, "PENDING": 9}
    return sorted(result.values(), key=lambda t: (order.get(t["id"], 99), t["id"]))


def norm_price(price: dict, root_specials: list[dict]) -> dict:
    """按固定顺序整理票价配置字段。"""
    out = {}
    for key in PRICE_ORDER:
        out[key] = price.get(key)
    out["currency"] = price.get("currency") or "CNY"
    out["pricingType"] = price.get("pricingType") or "distance"
    if out["segments"] is None:
        out["segments"] = []
    if out["transferDiscount"] is None:
        out["transferDiscount"] = {"enabled": False, "discount_amount": 0, "time_limit_minutes": 0}
    if not out["specialLines"]:
        out["specialLines"] = [normalize_special(s) for s in root_specials]
    else:
        out["specialLines"] = [normalize_special(s) for s in out["specialLines"]]
    if out["fare_cap"] is None:
        out["fare_cap"] = 0
    if out["default_fare"] is None:
        out["default_fare"] = 0
    return out


def normalize_special(rule: dict) -> dict:
    """统一特殊票价规则的结构。"""
    out = {"line": rule.get("line"), "all": bool(rule.get("all")), "fare": rule.get("fare")}
    if rule.get("segment"):
        seg = rule["segment"]
        out["segment"] = {"from": seg.get("from"), "to": seg.get("to")}
    return out


# ---------------------------------------------------------------------------
# 线级轨道图校验（§13）
# ---------------------------------------------------------------------------

def _hav_km(a, b):
    """两点大圆距离，km（与 tools/osm_tracks.py 同口径）。"""
    R = 6371.0088
    p1, p2 = math.radians(a[1]), math.radians(b[1])
    dp = p2 - p1
    dl = math.radians(b[0] - a[0])
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * R * math.asin(min(1.0, math.sqrt(h)))


def _point_at_km(path, cd, km):
    """折线上里程 km 处的经纬度（线性插值）。"""
    if km <= 0:
        return path[0]
    if km >= cd[-1]:
        return path[-1]
    lo, hi = 0, len(cd) - 1
    while hi - lo > 1:
        mid = (lo + hi) // 2
        if cd[mid] <= km:
            lo = mid
        else:
            hi = mid
    seg = cd[hi] - cd[lo]
    t = (km - cd[lo]) / seg if seg > 0 else 0.0
    return [path[lo][0] + (path[hi][0] - path[lo][0]) * t,
            path[lo][1] + (path[hi][1] - path[lo][1]) * t]


def check_geometry(lines, stations):
    """校验 `lines[id].geometry`（线级轨道图）。

    返回 (errors, warnings)：
      · errors：结构性问题，必须拦住（轨道 id 重复、NaN、里程越界、同轨道里程不接续…）；
      · warnings：站坐标离轨道较远（>400 m）。这不是几何的错，是站坐标本身的误差
        （§13.7 的 114 处待修），只提示不改。

    spans 是**按方向各存一条**的，所以「同轨道里程要接续」只能在方向内部顺着站序检查：
    相邻两站都用同一条轨道时，下一段的 from_km 必须等于上一段的 to_km。
    """
    errors, warnings = [], []
    station_xy = {s.get("name"): (s.get("lon"), s.get("lat")) for s in stations or []}
    for lid, line in (lines or {}).items():
        geom = line.get("geometry")
        if not isinstance(geom, dict):
            continue
        lname = line.get("name") or lid
        tracks = {}
        for t in geom.get("tracks") or []:
            tid = t.get("id")
            path = t.get("path") or []
            if not tid or tid in tracks:
                errors.append("%s：轨道 id 缺失或重复（%r）" % (lname, tid))
                continue
            if len(path) < 2:
                errors.append("%s/%s：顶点不足 2 个" % (lname, tid))
                continue
            ok = True
            for i, p in enumerate(path):
                if not (isinstance(p, list) and len(p) == 2 and
                        all(isinstance(v, (int, float)) for v in p)):
                    errors.append("%s/%s：第 %d 个顶点格式错" % (lname, tid, i))
                    ok = False
                    break
                lon, lat = p
                if not (math.isfinite(lon) and math.isfinite(lat)) or \
                        not (-180 <= lon <= 180 and -90 <= lat <= 90):
                    errors.append("%s/%s：第 %d 个顶点坐标非法（%r,%r）" % (lname, tid, i, lon, lat))
                    ok = False
                    break
            if not ok:
                continue
            cd = [0.0]
            for i in range(1, len(path)):
                cd.append(cd[-1] + _hav_km(path[i - 1], path[i]))
            total = cd[-1]
            declared = t.get("length_km")
            if declared is None or not isinstance(declared, (int, float)) or \
                    abs(declared - total) > max(0.05, total * 0.02):
                errors.append("%s/%s：length_km=%r 与实际 %.3f km 不符" % (lname, tid, declared, total))
            tracks[tid] = (path, cd, total)

        spans = {}
        for sp in geom.get("spans") or []:
            tid = sp.get("track")
            if tid not in tracks:
                errors.append("%s：span %s→%s 引用了不存在的轨道 %r"
                              % (lname, sp.get("from"), sp.get("to"), tid))
                continue
            k1, k2 = sp.get("from_km"), sp.get("to_km")
            total = tracks[tid][2]
            if not all(isinstance(v, (int, float)) and math.isfinite(v) for v in (k1, k2)):
                errors.append("%s：span %s→%s 里程非法（%r,%r）"
                              % (lname, sp.get("from"), sp.get("to"), k1, k2))
                continue
            if not (0 <= k1 <= total + 0.01 and 0 <= k2 <= total + 0.01):
                errors.append("%s：span %s→%s 里程越界（%.4f~%.4f，轨道长 %.3f）"
                              % (lname, sp.get("from"), sp.get("to"), k1, k2, total))
                continue
            if abs(k2 - k1) < 1e-6:
                errors.append("%s：span %s→%s 里程为零" % (lname, sp.get("from"), sp.get("to")))
                continue
            spans[(sp.get("from"), sp.get("to"))] = sp

        # 方向内部：同轨道相邻两段必须首尾相接
        for d in line.get("direction") or []:
            if d.get("is_future"):
                continue
            names = [s.get("name") for s in d.get("station") or []]
            prev = None   # (track, to_km)
            for a, b in zip(names, names[1:]):
                sp = spans.get((a, b))
                if not sp:
                    # OSM 缺站/缺段时这一段本来就没有 span，接续检查要从这里断开，
                    # 否则会把「中间缺了一段」误报成里程跳变（6 号线郝家府就是这种）。
                    prev = None
                    continue
                if prev and sp["track"] == prev[0]:
                    # 环线里站对可能跨在链的首尾接缝上，里程差按「模全长」算
                    gap = abs(sp["from_km"] - prev[1])
                    track_len = tracks[sp["track"]][2]
                    gap = min(gap, abs(gap - track_len))
                    if gap > 0.02:
                        errors.append("%s/%s：%s→%s 与前一段里程不接续（%.4f vs %.4f）"
                                      % (lname, d.get("id"), a, b, prev[1], sp["from_km"]))
                prev = (sp["track"], sp["to_km"])

        # 站坐标离轨道太远（只警告：这是站坐标误差，不是几何错误）
        for sp in spans.values():
            tid = sp["track"]
            path, cd, _ = tracks[tid]
            for end, km in (("from", sp["from_km"]), ("to", sp["to_km"])):
                nm = sp.get(end)
                xy = station_xy.get(nm)
                if not xy or xy[0] is None:
                    continue
                p = _point_at_km(path, cd, km)
                dist = _hav_km(p, xy) * 1000
                if dist > 400:
                    warnings.append("%s：%s 站坐标距轨道 %.0f m" % (lname, nm, dist))
    # 去重（同一站会在两条方向 span 里各出现一次）
    return errors, sorted(set(warnings))


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------

def check_v2_format(data: dict, path: str) -> None:
    """内置地图必须是 v2：站点为数组、link/formation 为数组、换乘在根级。

    v1（stations 以站名为键、facilities 根级字典、站内内联 transfers）的解析器
    已从 App 侧移除，这里在数据入口处把住，避免旧结构混进内置地图后静默失效。
    """
    stations = data.get("stations")
    if not isinstance(stations, list):
        raise SystemExit(f"{path}：v2 地图的 stations 必须是数组")
    if "facilities" in data:
        raise SystemExit(f"{path}：v2 地图不应再有根级 facilities")
    for station in stations:
        if not isinstance(station, dict) or not station.get("name"):
            raise SystemExit(f"{path}：站点缺少 name 字段")
        if "transfers" in station:
            raise SystemExit(f"{path}：站点 {station['name']} 仍有 v1 内联 transfers")
        link = station.get("link")
        if link is not None and not isinstance(link, list):
            raise SystemExit(f"{path}：站点 {station['name']} 的 link 必须是数组")
    for line_id, line in (data.get("lines") or {}).items():
        formation = line.get("formation")
        if formation is not None and not isinstance(formation, list):
            raise SystemExit(f"{path}：线路 {line_id} 的 formation 必须是数组")
        link = line.get("link")
        if link is not None and not isinstance(link, list):
            raise SystemExit(f"{path}：线路 {line_id} 的 link 必须是数组")


# 统一入口：字段顺序、方向 id 与票价结构都在这里定型，App 只认这一种格式。
def unify(path: str) -> dict:
    """统一单份地图的结构与字段并写回文件。"""
    with io.open(path, encoding="utf-8") as handle:
        data = json.load(handle)

    key_city = data.get("key_city")
    if key_city not in OPERATORS:
        raise SystemExit(f"未知城市：{key_city}（{path}）")
    check_v2_format(data, path)

    lines = data.get("lines") or {}
    order = list(lines.keys())

    # 0. 线级轨道图校验（有 geometry 对象的城市才查；没生成轨道的城市直接跳过）
    geo_errors, geo_warnings = check_geometry(lines, data.get("stations") or [])
    if geo_errors:
        head = "\n  ".join(geo_errors[:20])
        raise SystemExit("%s 轨道几何校验未通过（%d 处）：\n  %s"
                         % (key_city, len(geo_errors), head))
    if geo_warnings:
        print("%s 轨道几何提示：%d 处站坐标离轨道 >400 m（站坐标本身待修，不阻断）"
              % (key_city, len(geo_warnings)))

    # 1. 方向 id 与线路字段集
    dir_key_to_id = build_direction_ids(lines, key_city)
    norm_lines(lines, key_city)
    check_missing_segment_distances(lines)

    # 2. 规则表
    headway = convert_headway(data.get("headway_rules") or [])
    headway_by_line = {item["id"]: item for item in headway}
    for line_id, source in HEADWAY_INHERIT.items():
        if line_id in lines and line_id not in headway_by_line and source in headway_by_line:
            headway_by_line[line_id] = {"id": line_id,
                                        "periods": [dict(p) for p in headway_by_line[source]["periods"]]}
    headway = sorted(headway_by_line.values(), key=lambda h: order.index(h["id"]) if h["id"] in order else 999)

    crowd = convert_crowd(data.get("crowd_rules") or [], dir_key_to_id)
    for line_id, source in CROWD_INHERIT.items():
        if line_id not in lines or source not in lines:
            continue
        source_dirs = [d.get("id") for d in lines[source].get("direction") or []]
        source_periods = next((crowd[d] for d in source_dirs if crowd.get(d)), None)
        if not source_periods:
            continue
        for direction in lines[line_id].get("direction") or []:
            if not crowd.get(direction["id"]):
                crowd[direction["id"]] = [dict(p) for p in source_periods]
    filled, no_rule_lines = fill_crowd(crowd, lines)
    crowd_rules = [{"id": dir_id, "periods": periods}
                   for dir_id, periods in crowd.items() if periods]

    # 3. 运营时间：本线记录在前，全局兜底记录在最后
    city_open = OPEN_TIMES[key_city]
    open_times = []
    for line_id in order:
        if line_id in city_open:
            start, end = city_open[line_id]
            open_times.append({"line_id": line_id, "start_time": start, "end_time": end})
    if "_global" in city_open:
        start, end = city_open["_global"]
        open_times.append({"line_id": None, "start_time": start, "end_time": end})

    # 4. 组装
    out = {}
    out["key_city"] = key_city
    out["author"] = AUTHOR
    out["version"] = VERSION
    out["create_date"] = data.get("create_date") or ""
    out["update_date"] = UPDATE_DATE
    out["other_cities"] = data.get("other_cities") or []

    params = dict(OP_PARAM_DEFAULT)
    params.update({k: v for k, v in (data.get("operation_params") or {}).items() if v is not None})
    out["operation_params"] = {k: params[k] for k in OP_PARAM_DEFAULT}

    out["price"] = norm_price(data.get("price") or {}, data.get("special_line_rules") or [])

    transfers = data.get("transfers") or []
    out["transfer_types"] = norm_transfer_types(transfers, data.get("transfer_types"))

    companies = OPERATORS[key_city]
    for company in companies:
        unknown = [lid for lid in company["Lines"] if lid not in lines]
        if unknown:
            raise SystemExit(f"{key_city} 运营公司 {company['Id']} 引用了不存在的线路：{unknown}")
    assigned = {lid for company in companies for lid in company["Lines"]}
    missing = [lid for lid in order if lid not in assigned]
    if missing:
        raise SystemExit(f"{key_city} 有线路未分配运营公司：{missing}")
    out["operator_companies"] = companies

    out["stations"] = [ordered(s, STATION_ORDER, {"otherNames": [], "lines": []})
                       for s in data.get("stations") or []]

    out["lines"] = {lid: ordered(line, LINE_ORDER) for lid, line in lines.items()}
    # 方向内部也按统一键序输出
    for line in out["lines"].values():
        direction_out = []
        for direction in line.get("direction") or []:
            item = ordered(direction, DIR_ORDER)
            item["station"] = [ordered(s, ["name", "next", "dwell_time"]) for s in direction.get("station") or []]
            direction_out.append(item)
        line["direction"] = direction_out

    out["transfers"] = [ordered(t, TRANSFER_ORDER) for t in transfers]
    out["open_times"] = open_times
    out["headway_rules"] = headway
    out["crowd_rules"] = crowd_rules
    out["dwell_rules"] = [ordered(d, ["scope", "line", "seconds"]) for d in data.get("dwell_rules") or []]
    out["speed_limits"] = data.get("speed_limits") or []
    out["special_line_rules"] = []
    out["virtual_transfers"] = [ordered(v, ["station_a", "station_b", "time_minutes", "security_check",
                                            "via_directions"])
                                for v in data.get("virtual_transfers") or []]
    out["station_modes"] = data.get("station_modes") or []
    out["depots"] = data.get("depots") or []
    out["labels"] = data.get("labels") or []
    out["zones"] = data.get("zones") or []
    out["run_time_calibration"] = data.get("run_time_calibration")
    out["basemap"] = data.get("basemap")
    # 历史时间轴原样透传（由 build_city_history / inject_trams 生成）
    out["history"] = data.get("history")

    # 根级键顺序校验
    assert list(out.keys()) == ROOT_ORDER, list(out.keys())

    out["_stats"] = {
        "lines": len(out["lines"]),
        "directions": sum(len(l.get("direction") or []) for l in out["lines"].values()),
        "crowd_filled": filled,
        "crowd_no_rule_lines": no_rule_lines,
    }
    return out


def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true", help="只校验不写盘")
    args = parser.parse_args()

    files = ["北京地铁.json", "徐州地铁.json", "南京地铁.json", "成都地铁.json",
             "重庆地铁.json", "郑州地铁.json", "天津地铁.json", "苏州地铁.json",
             "广州地铁.json", "深圳地铁.json"]
    for name in files:
        path = os.path.join(MAP_DIR, name)
        result = unify(path)
        stats = result.pop("_stats")
        text = json.dumps(result, ensure_ascii=False, indent=2) + "\n"
        if not args.check:
            with io.open(path, "w", encoding="utf-8", newline="\n") as handle:
                handle.write(text)
        print(f"{name}: 线路 {stats['lines']} / 方向 {stats['directions']} / "
              f"拥挤度继承补齐 {stats['crowd_filled']} 个方向 / "
              f"无规则的专线 {stats['crowd_no_rule_lines']} / 体积 {len(text.encode('utf-8'))/1024:.0f} KB")
    return 0


if __name__ == "__main__":
    sys.exit(main())
