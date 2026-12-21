import json, sys, math
from collections import Counter

path = sys.argv[1]
kw = sys.argv[2] if len(sys.argv) > 2 else ""
d = json.load(open(path, encoding="utf-8"))
els = d["elements"]
print("elements", len(els), Counter(e.get("type") for e in els))
print("node w/lat", sum(1 for e in els if e.get("type") == "node" and "lat" in e))
print("way w/geom", sum(1 for e in els if e.get("type") == "way" and e.get("geometry")))

nodes = {e["id"]: e for e in els if e.get("type") == "node"}
ways = {e["id"]: e for e in els if e.get("type") == "way"}
rels = [e for e in els if e.get("type") == "relation" and (e.get("tags") or {}).get("route")]
print("route rels", len(rels), Counter((r["tags"].get("route"), r["tags"].get("network")) for r in rels).most_common(12))

def hav(a, b):
    """两点球面大圆距离，单位 km。"""
    lon1, lat1, lon2, lat2 = map(math.radians, [a[0], a[1], b[0], b[1]])
    return 6371 * 2 * math.asin(math.sqrt(math.sin((lat2-lat1)/2)**2 + math.cos(lat1)*math.cos(lat2)*math.sin((lon2-lon1)/2)**2))

sub = [r for r in rels if r["tags"].get("route") in ("subway", "monorail", "light_rail", "tram")]
print("=== 城市轨道 relation", len(sub))
for r in sub:
    t = r["tags"]
    if kw and kw not in ((t.get("network") or "") + (t.get("name") or "")):
        continue
    st, nm, wl, miss = [], 0, 0.0, 0
    for m in r.get("members", []):
        if m["type"] == "node" and str(m.get("role") or "").startswith("stop"):
            n = nodes.get(m["ref"])
            if n and "lat" in n:
                st.append((n["lat"], n["lon"]))
                if (n.get("tags") or {}).get("name"):
                    nm += 1
            else:
                miss += 1
        if m["type"] == "way":
            w = ways.get(m["ref"])
            if w and w.get("geometry"):
                g = w["geometry"]
                for i in range(len(g)-1):
                    wl += hav((g[i]["lon"], g[i]["lat"]), (g[i+1]["lon"], g[i+1]["lat"]))
    sl = sum(hav((st[i][1], st[i][0]), (st[i+1][1], st[i+1][0])) for i in range(len(st)-1)) if st else 0
    print(f'{r["id"]:>10} ref={str(t.get("ref")):<8} stops={len(st):<3} miss={miss:<3} named={nm:<3} '
          f'way={wl:.1f}km stop={sl:.1f}km  {str(t.get("name"))[:44]}')
