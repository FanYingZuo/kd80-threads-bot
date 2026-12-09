"""KD80 本機儀表板：從 Docker 的 MySQL 讀取資料，產生 dashboard/index.html（只讀，不寫入資料庫）。

用法（在 kd80 資料夾執行）：
    python dashboard/build_dashboard.py
然後用瀏覽器打開 dashboard/index.html。每次要看最新資料就重跑一次。
輸出含有研究資料，不要上傳或公開分享（富果行情只供自己研究）。
"""
import csv
import datetime as dt
import html
import io
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "index.html")
DB_CONTAINER = "kd80-db-1"
SCHEDULER_CONTAINER = "kd80-scheduler-1"
STATS_START = "2026-11-30"   # 與 DayReportBuilder.STATS_START 相同
COST = "0.585"               # 與 Performance.ROUND_TRIP_COST 相同


def wilson(wins: int, n: int, z: float = 1.959963984540054):
    """勝率的 Wilson 95% 信賴區間（%）。"""
    if n == 0:
        return 0.0, 0.0
    p = wins / n
    center = (p + z * z / (2 * n)) / (1 + z * z / n)
    half = z * ((p * (1 - p) / n + z * z / (4 * n * n)) ** 0.5) / (1 + z * z / n)
    return max(0.0, center - half) * 100, min(1.0, center + half) * 100


def mysql(sql: str):
    """在資料庫容器內執行 SQL（密碼只在容器內讀取環境變數，不經過本機）。回傳 (欄位, 列)。"""
    cmd = ["docker", "exec", "-i", DB_CONTAINER, "sh", "-c",
           'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --batch kd80']
    p = subprocess.run(cmd, input=sql.encode("utf-8"), capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode("utf-8", "replace").strip())
    rows = list(csv.reader(io.StringIO(p.stdout.decode("utf-8"), newline=""), delimiter="\t"))
    if not rows:
        return [], []
    return rows[0], rows[1:]


def scalar(sql: str, default="0"):
    _, rows = mysql(sql)
    return rows[0][0] if rows and rows[0][0] not in ("NULL", "") else default


def table(headers, rows, empty="（無資料）"):
    if not rows:
        return f'<p class="muted">{empty}</p>'
    th = "".join(f"<th>{html.escape(h)}</th>" for h in headers)
    body = []
    for r in rows:
        tds = "".join(f"<td>{html.escape(c) if c != 'NULL' else '<span class=muted>—</span>'}</td>" for c in r)
        body.append(f"<tr>{tds}</tr>")
    return f"<div class='wrap'><table><thead><tr>{th}</tr></thead><tbody>{''.join(body)}</tbody></table></div>"


def card(label, value, note=""):
    return (f"<div class='card'><div class='label'>{html.escape(label)}</div>"
            f"<div class='value'>{html.escape(value)}</div>"
            f"<div class='note'>{html.escape(note)}</div></div>")


def report_preview():
    """用唯讀的 report 指令組出最新戰報（含績效、對照組、出場時點、假設追蹤）。失敗時回傳說明，不中斷儀表板。"""
    root = os.path.dirname(HERE)
    try:
        p = subprocess.run(["docker", "compose", "--profile", "tools", "run", "--rm", "-T", "app", "report"],
                           cwd=root, capture_output=True, timeout=180)
    except (OSError, subprocess.TimeoutExpired) as e:
        return html.escape(f"（無法執行 report 指令：{e}）")
    text = p.stdout.decode("utf-8", "replace")
    posts = [ln for ln in text.splitlines() if not ln.startswith(("20", "12-")) or "===" in ln]  # 去掉日誌行
    body = "\n".join(posts).strip()
    if p.returncode != 0 or not body:
        err = p.stderr.decode("utf-8", "replace").strip().splitlines()[-5:]
        return html.escape("（report 指令失敗）\n" + "\n".join(err))
    return html.escape(body)


def scheduler_log(lines=40):
    p = subprocess.run(["docker", "logs", "--tail", str(lines), SCHEDULER_CONTAINER],
                       capture_output=True)
    text = (p.stdout + p.stderr).decode("utf-8", "replace").strip()
    return html.escape(text) if text else "（無紀錄）"


def build():
    now = dt.datetime.now().strftime("%Y-%m-%d %H:%M:%S")

    # ---- 概況
    stocks = scalar("SELECT COUNT(*) FROM stocks")
    bars_total = scalar("SELECT COUNT(*) FROM daily_bars")
    latest_date = scalar("SELECT MAX(trade_date) FROM daily_bars", "—")
    latest_count = scalar(f"SELECT COUNT(*) FROM daily_bars WHERE trade_date = '{latest_date}'") \
        if latest_date != "—" else "0"
    locked = scalar("SELECT COUNT(*) FROM stock_trigger_states WHERE is_locked = 1")
    open_issues = scalar("SELECT COUNT(*) FROM data_issues WHERE resolved = 0")
    sig_status = dict(mysql("SELECT status, COUNT(*) FROM signals GROUP BY status")[1])
    sig_total = str(sum(int(v) for v in sig_status.values()))
    sig_detail = " / ".join(f"{k} {v}" for k, v in sig_status.items()) or "無"

    cards = "".join([
        card("上市股票數", stocks, "stocks 主檔"),
        card("最新日K", latest_date, f"{latest_count} 檔"),
        card("日K總筆數", bars_total, "daily_bars"),
        card("訊號總數", sig_total, sig_detail),
        card("鎖定中股票", locked, "stock_trigger_states"),
        card("未解決問題", open_issues, "data_issues"),
    ])

    # ---- 日K每日筆數（最近 30 天）
    _, rows = mysql("SELECT trade_date, COUNT(*) FROM daily_bars GROUP BY trade_date "
                    "ORDER BY trade_date DESC LIMIT 30")
    bars_by_day = table(["交易日", "檔數"], rows)

    # ---- 訊號
    h, rows = mysql(
        "SELECT s.signal_no, st.stock_code, st.stock_name, s.signal_date, "
        "ROUND(s.k_1300,2), ROUND(s.k_close,2), s.price_1300, s.close_price, "
        "ROUND(s.simulated_cost,3), ROUND(s.chg_pct,2), s.calc_version, s.status "
        "FROM signals s JOIN stocks st ON st.id = s.stock_id ORDER BY s.signal_date, s.signal_no")
    signals = table(["編號", "代號", "名稱", "訊號日", "盤中K", "收盤K", "盤中價", "收盤價",
                     "模擬成本", "漲跌幅%", "版本", "狀態"], rows, "尚無訊號")

    # ---- 盤中快照（最近一個日期）
    snap_date = scalar("SELECT MAX(trade_date) FROM snapshots_1300", "—")
    if snap_date != "—":
        h, rows = mysql(
            "SELECT st.stock_code, st.stock_name, s.last_price, s.volume, s.market_time, s.fetched_at "
            f"FROM snapshots_1300 s JOIN stocks st ON st.id = s.stock_id "
            f"WHERE s.trade_date = '{snap_date}' ORDER BY st.stock_code")
        snaps = table(["代號", "名稱", "成交價", "量", "行情時間", "查詢時間"], rows)
        snap_title = f"盤中快照（{snap_date}，{len(rows)} 檔）"
    else:
        snaps = table([], [], "尚無盤中快照")
        snap_title = "盤中快照"

    # ---- 結算與投票
    _, rows = mysql(
        "SELECT st.stock_code, st.stock_name, r.next_date, r.open_price, r.high_price, "
        "r.close_price, ROUND(r.return_open,2), ROUND(r.return_high,2), r.limit_flag "
        "FROM signal_results r JOIN signals s ON s.id = r.signal_id "
        "JOIN stocks st ON st.id = s.stock_id ORDER BY r.next_date")
    results = table(["代號", "名稱", "結算日", "開", "高", "收", "開盤報酬%", "最高報酬%", "漲跌停"],
                    rows, "尚無結算（隔日資料還沒跑過）")
    # 每格「獲利／交易」（STAT-002）：只數獲利票看不出勝率，要同時看分母
    settled_where = (f"s.status = 'DONE' AND s.signal_date >= '{STATS_START}'")
    _, rows = mysql(
        "SELECT b.indicator_code, b.bucket_code, SUM(r.vote_eligible), COUNT(*), "
        "ROUND(100 * SUM(r.vote_eligible) / COUNT(*), 1), ROUND(AVG(r.return_open) - " + COST + ", 2) "
        "FROM signal_buckets b JOIN signals s ON s.id = b.signal_id JOIN signal_results r ON r.signal_id = s.id "
        f"WHERE {settled_where} GROUP BY b.indicator_code, b.bucket_code ORDER BY b.indicator_code, b.bucket_code")
    votes = table(["分類", "格子", "獲利", "交易", "勝率%", "平均淨報酬%"], rows, "尚無已結算交易")

    # ---- 績效（PERF-001）：淨報酬 = 毛報酬 − 0.585%
    _, perf = mysql(
        "SELECT COUNT(*), SUM(r.vote_eligible), ROUND(AVG(r.return_open) - " + COST + ", 2), "
        "ROUND(MIN(r.return_open) - " + COST + ", 2), ROUND(AVG(r.return_close) - " + COST + ", 2) "
        f"FROM signals s JOIN signal_results r ON r.signal_id = s.id WHERE {settled_where}")
    n, wins, mean_net, worst, mean_close = (perf[0] if perf else ["0", "0", "NULL", "NULL", "NULL"])
    n_i, w_i = int(n or 0), int(wins if wins not in ("NULL", "") else 0)
    lo, hi = wilson(w_i, n_i)
    perf_cards = "".join([
        card("已結算交易", str(n_i), f"獲利 {w_i} 筆"),
        card("勝率", f"{100 * w_i / n_i:.1f}%" if n_i else "—", f"95% 區間 {lo:.0f}～{hi:.0f}%" if n_i else ""),
        card("平均淨報酬", f"{mean_net}%" if mean_net != "NULL" else "—", "隔日開盤賣出，每筆期望值"),
        card("最大單筆虧損", f"{worst}%" if worst != "NULL" else "—", "淨報酬"),
        card("持有到隔日收盤", f"{mean_close}%" if mean_close != "NULL" else "—", "平均淨報酬"),
    ])

    # ---- 資料問題
    _, rows = mysql("SELECT issue_date, IFNULL(stock_id,'—'), error_type, detail, attempts, resolved "
                    "FROM data_issues ORDER BY resolved, created_at DESC LIMIT 50")
    issues = table(["日期", "股票ID", "類型", "內容", "次數", "已解決"], rows, "沒有問題紀錄")

    # ---- 貼文紀錄
    _, rows = mysql("SELECT post_date, seq, posted_at, LEFT(body, 80) FROM post_ledger "
                    "ORDER BY post_date DESC, seq LIMIT 30")
    posts = table(["日期", "第幾則", "發出時間", "內容（前 80 字）"], rows, "尚無貼文紀錄（dry-run 只印出不記錄）")

    log = scheduler_log()
    preview = report_preview()

    page = f"""<!doctype html>
<html lang="zh-Hant"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>KD80 儀表板</title>
<style>
:root {{ --bg:#f6f7f9; --fg:#1d2330; --muted:#7a8291; --card:#fff; --line:#e3e6ec; --accent:#2b6cb0; }}
@media (prefers-color-scheme: dark) {{
  :root {{ --bg:#15181f; --fg:#e7eaf0; --muted:#8a93a3; --card:#1e232d; --line:#2e3542; --accent:#6aa7e8; }}
}}
* {{ box-sizing: border-box; }}
body {{ margin:0; font:14px/1.5 -apple-system,"Segoe UI","Microsoft JhengHei",sans-serif; background:var(--bg); color:var(--fg); }}
header {{ padding:18px 24px; border-bottom:1px solid var(--line); background:var(--card); }}
header h1 {{ margin:0; font-size:20px; }}
header .sub {{ color:var(--muted); font-size:12px; margin-top:2px; }}
main {{ padding:20px 24px; max-width:1280px; margin:0 auto; }}
.cards {{ display:grid; grid-template-columns:repeat(auto-fit,minmax(170px,1fr)); gap:12px; margin-bottom:20px; }}
.card {{ background:var(--card); border:1px solid var(--line); border-radius:10px; padding:12px 14px; }}
.card .label {{ color:var(--muted); font-size:12px; }}
.card .value {{ font-size:22px; font-weight:600; margin:2px 0; }}
.card .note {{ color:var(--muted); font-size:12px; }}
section {{ background:var(--card); border:1px solid var(--line); border-radius:10px; padding:14px 16px; margin-bottom:16px; }}
section h2 {{ font-size:15px; margin:0 0 10px; color:var(--accent); }}
.wrap {{ overflow-x:auto; }}
table {{ border-collapse:collapse; width:100%; font-size:13px; }}
th, td {{ text-align:left; padding:6px 8px; border-bottom:1px solid var(--line); white-space:nowrap; }}
th {{ color:var(--muted); font-weight:500; }}
.muted {{ color:var(--muted); }}
pre {{ background:var(--bg); border:1px solid var(--line); border-radius:8px; padding:10px; max-height:360px; overflow:auto; font-size:12px; white-space:pre-wrap; }}
pre.tall {{ max-height:720px; }}
.grid2 {{ display:grid; grid-template-columns:1fr 1fr; gap:16px; }}
@media (max-width: 900px) {{ .grid2 {{ grid-template-columns:1fr; }} }}
</style></head>
<body>
<header>
  <h1>KD80 研究儀表板</h1>
  <div class="sub">產生時間 {now}　·　資料來源：Docker 的 MySQL（只讀）　·　僅供自己研究，不要公開分享</div>
</header>
<main>
  <div class="cards">{cards}</div>

  <section><h2>績效（{STATS_START} 起、扣交易成本 {COST}%）</h2><div class="cards">{perf_cards}</div></section>

  <section><h2>最新戰報預覽（唯讀 report 指令：績效、對照組、出場時點、假設追蹤）</h2><pre class="tall">{preview}</pre></section>

  <section><h2>訊號</h2>{signals}</section>

  <div class="grid2">
    <section><h2>結算與報酬</h2>{results}</section>
    <section><h2>分類統計（獲利／交易）</h2>{votes}</section>
  </div>

  <div class="grid2">
    <section><h2>日K每日檔數（最近 30 天）</h2>{bars_by_day}</section>
    <section><h2>{html.escape(snap_title)}</h2>{snaps}</section>
  </div>

  <section><h2>資料問題</h2>{issues}</section>

  <section><h2>貼文紀錄</h2>{posts}</section>

  <section><h2>排程紀錄（最後 40 行）</h2><pre>{log}</pre></section>
</main>
</body></html>
"""
    with open(OUT, "w", encoding="utf-8") as f:
        f.write(page)
    return OUT


if __name__ == "__main__":
    try:
        print("已產生：", build())
    except RuntimeError as e:
        print("讀取資料庫失敗：", e, file=sys.stderr)
        sys.exit(1)
