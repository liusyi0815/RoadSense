"""把 RoadSense 的一次錄影轉成方便閱讀的 Excel 檔。原始檔只讀取，不會更動。

用法：  python tools/convert_session.py <錄影資料夾或 .zip>
需要：  pip install openpyxl
輸出：  在輸入檔旁邊產生 <名稱>_整理版.xlsx
"""
import csv
import io
import json
import math
import statistics
import sys
import zipfile
from bisect import bisect_left
from datetime import datetime, timedelta
from pathlib import Path

from openpyxl import Workbook
from openpyxl.cell import WriteOnlyCell
from openpyxl.styles import Font

EXCEL_MAX_ROWS = 1_048_575  # 扣掉標題列
TAIWAN = timedelta(hours=8)
TEXT_COLUMNS = {"saved_file", "video_file"}
# 各檔案用來對齊的時間欄位
TIME_COLUMN = {"acc": "t_ns", "gyro": "t_ns", "gps": "t_ns", "fps": "t_ns", "compass": "t_ns",
               "frames": "cam_ts_ns"}


class Source:
    """從資料夾或 zip 讀檔（zip 不解壓縮）。"""

    def __init__(self, path):
        self.zip = zipfile.ZipFile(path) if path.is_file() else None
        if self.zip:
            metas = [n for n in self.zip.namelist() if n.split("/")[-1] == "meta.json"]
        else:
            metas = [str(p) for p in path.rglob("meta.json")]
        if len(metas) != 1:
            sys.exit(f"應該要剛好有 1 個 meta.json，但找到 {len(metas)} 個：{path}")
        self.base = metas[0][: -len("meta.json")]

    def text(self, name):
        if self.zip:
            return self.zip.read(self.base + name).decode("utf-8-sig")
        return Path(self.base + name).read_text(encoding="utf-8-sig")

    def has(self, name):
        if self.zip:
            return self.base + name in self.zip.namelist()
        return Path(self.base + name).exists()

    def table(self, name):
        rows = list(csv.reader(io.StringIO(self.text(name + ".csv"))))
        header, body = rows[0], [r for r in rows[1:] if len(r) == len(rows[0])]
        i = header.index(TIME_COLUMN[name])
        if any(not r[i].isdigit() for r in body):
            sys.exit(f"{name}.csv 的時間欄位不是完整整數，可能被 Excel 存檔過。請改用手機上的原始檔。")
        times = [int(r[i]) for r in body]
        if "time" in header:  # APP 的手機時間；整理版改用 GPS 校正過的 time_tw
            j = header.index("time")
            header, body = header[:j] + header[j + 1:], [r[:j] + r[j + 1:] for r in body]
        return header, body, times


def value(name, text):
    if text == "" or name in TEXT_COLUMNS:
        return text or None
    return int(text) if text.lstrip("-").isdigit() else float(text)


def convert(path):
    src = Source(path)
    meta = json.loads(src.text("meta.json"))
    start_ns = meta["start_elapsed_ns"]
    names = ("gps", "fps", "frames", "acc", "gyro", "compass")  # 0.2.0 以前沒有 compass
    tables = {n: src.table(n) for n in names if src.has(n + ".csv")}

    # UTC 毫秒 = t_ns / 1e6 + offset。有 GPS 就用 GPS 時間，否則用手機時鐘。
    phone_offset = meta["start_wall_ms"] - start_ns / 1e6
    gps_head, gps_rows, gps_ns = tables["gps"]
    if gps_rows:
        u = gps_head.index("utc_ms")
        offset = statistics.median(int(r[u]) - t / 1e6 for r, t in zip(gps_rows, gps_ns))
        clock = f"GPS 時間（手機時鐘與 GPS 相差 {(phone_offset - offset) / 1000:+.2f} 秒，已校正）"
    else:
        offset = phone_offset
        clock = "手機時鐘（這次沒有 GPS 資料，無法校正）"

    def taiwan(ns):
        t = datetime(1970, 1, 1) + TAIWAN + timedelta(milliseconds=round(ns / 1e6 + offset))
        return t.strftime("%Y-%m-%d, %H:%M:%S:") + f"{t.microsecond // 1000:03d}"

    wb = Workbook(write_only=True)

    def cell(ws, v, fmt=None, bold=False):
        c = WriteOnlyCell(ws, v)
        if fmt:
            c.number_format = fmt
        if bold:
            c.font = Font(bold=True)
        return c

    def sheet(title, header, widths):
        ws = wb.create_sheet(title)
        ws.freeze_panes = "A2"
        for i, w in enumerate(widths):
            ws.column_dimensions[chr(65 + i)].width = w
        ws.append([cell(ws, h, bold=True) for h in header])
        return ws

    # ---- 每秒彙整 ----
    # 垂直方向 = 整趟平均加速度的方向（重力），所以手機傾斜也適用
    acc_head, acc_rows, acc_ns = tables["acc"]
    k = [acc_head.index(c) for c in ("ax", "ay", "az")]
    xyz = [tuple(float(r[i]) for i in k) for r in acc_rows]
    mean = [statistics.fmean(c) for c in zip(*xyz)]
    g = math.sqrt(sum(c * c for c in mean))
    bins = {}
    for ns, a in zip(acc_ns, xyz):
        vertical = sum(p * q for p, q in zip(a, mean)) / g - g
        total2 = sum((p - q) ** 2 for p, q in zip(a, mean))
        bins.setdefault((ns - start_ns) // 10**9, []).append((vertical, total2))

    f_head, f_rows, f_ns = tables["frames"]
    is_video = "video_file" in f_head
    s = f_head.index("video_file" if is_video else "saved_file")
    media = {}  # 第幾秒 -> 影片檔與影片內秒數；舊版錄影則是照片檔名
    for r, ns in zip(f_rows, f_ns):
        if not r[s]:
            continue
        sec = max(0, (ns - start_ns) // 10**9)
        if is_video:
            media.setdefault(sec, [r[s], round(float(r[f_head.index("video_time_s")]), 2)])
        else:
            media.setdefault(sec, []).append(r[s].split("/")[-1])
    media_head = ["影片檔", "影片第幾秒"] if is_video else ["照片1", "照片2", "照片3"]

    headings = {}
    if "compass" in tables:
        c_head, c_rows, c_ns = tables["compass"]
        h = c_head.index("heading_deg")
        for r, ns in zip(c_rows, c_ns):
            if r[h]:
                a = math.radians(float(r[h]))
                headings.setdefault((ns - start_ns) // 10**9, []).append((math.sin(a), math.cos(a)))

    def heading(sec):
        """角度不能直接平均（359 度和 1 度的平均是 0 度），所以平均方向向量。"""
        v = headings.get(sec)
        if not v:
            return None
        return round(math.degrees(math.atan2(sum(x for x, _ in v), sum(y for _, y in v))), 1) % 360

    ws = sheet("每秒彙整",
               ["time_s", "time_tw", "lat", "lon", "車速_kmh", "GPS誤差_m",
                "垂直震動RMS_ms2", "垂直震動最大_ms2", "三軸震動RMS_ms2", "羅盤_度"] + media_head,
               [8, 24, 12, 12, 10, 11, 18, 18, 18, 10] + ([16, 12] if is_video else [30] * 3))
    gi = {c: gps_head.index(c) for c in ("lat", "lon", "speed_mps", "h_acc_m")}
    for sec in sorted(set(bins) | set(media)):
        begin = start_ns + sec * 10**9
        mid = begin + 5 * 10**8
        # 最接近這一秒中間的 GPS，相差超過 1 秒就留空
        j = bisect_left(gps_ns, mid)
        near = min((n for n in (j - 1, j) if 0 <= n < len(gps_ns)),
                   key=lambda n: abs(gps_ns[n] - mid), default=None)
        fix = [None] * 4
        if near is not None and abs(gps_ns[near] - mid) <= 10**9:
            r = gps_rows[near]
            fix = [value(c, r[gi[c]]) for c in ("lat", "lon", "speed_mps", "h_acc_m")]
            if fix[2] is not None:
                fix[2] = round(fix[2] * 3.6, 1)
        shake = [None] * 3
        if sec in bins:
            v = [b[0] for b in bins[sec]]
            shake = [round(math.sqrt(statistics.fmean(x * x for x in v)), 3),
                     round(max(abs(x) for x in v), 3),
                     round(math.sqrt(statistics.fmean(b[1] for b in bins[sec])), 3)]
        ws.append([sec, taiwan(begin), *fix, *shake, heading(sec), *media.get(sec, [])[:3]])

    # ---- 原始資料 + 可讀時間 ----
    for name, (header, rows, times) in tables.items():
        for part in range(0, max(len(rows), 1), EXCEL_MAX_ROWS):
            title = name if part == 0 else f"{name}_{part // EXCEL_MAX_ROWS + 1}"
            ws = sheet(title, ["time_s", "time_tw"] + header, [10, 24] + [18] * len(header))
            for r, ns in zip(rows[part:part + EXCEL_MAX_ROWS], times[part:part + EXCEL_MAX_ROWS]):
                out = [cell(ws, round((ns - start_ns) / 1e9, 4), "0.000"), taiwan(ns)]
                for h, t in zip(header, r):
                    v = value(h, t)
                    out.append(cell(ws, v, "0") if isinstance(v, int) else v)
                ws.append(out)

    # ---- 說明 ----
    tilt = math.degrees(math.acos(max(-1, min(1, mean[1] / g))))
    ws = sheet("說明", ["項目", "內容"], [22, 90])
    for row in [
        ("錄影", meta["session_id"]),
        ("長度（秒）", meta["duration_s"]),
        ("time_s", "開始錄製後第幾秒。每秒彙整的 0 代表第 0 到 1 秒"),
        ("time_tw", "台灣時間（年-月-日, 時:分:秒:毫秒）。文字格式，計算請用 time_s。依據：" + clock),
        ("垂直震動", "加速度投影到重力方向後扣掉重力，單位 m/s²。沒有做 ISO 2631 頻率加權，不是 aw 或 VDV"),
        ("三軸震動", "三軸各自扣掉整趟平均值後的合成 RMS，單位 m/s²"),
        ("手機傾斜（度）", round(tilt, 1)),
        ("重力方向", "用整趟平均計算，錄影中途如果移動過手機，垂直震動會不準"),
        ("羅盤", "後鏡頭朝向，磁北 0、東 90。車體金屬和磁吸手機架會影響準確度"),
        ("GPS", "每秒彙整取最接近的一筆，相差超過 1 秒則留空"),
    ]:
        ws.append(row)

    out = path.with_name((path.stem if path.is_file() else path.name) + "_整理版.xlsx")
    try:
        wb.save(out)
    except PermissionError:
        sys.exit(f"無法寫入 {out}，請先在 Excel 關閉這個檔案。")
    print(f"完成：{out}")
    print("時間依據：" + clock)
    return out


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
        sys.stderr.reconfigure(encoding="utf-8")
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    target = Path(sys.argv[1]).resolve()
    if not target.exists():
        sys.exit(f"找不到：{target}")
    convert(target)
