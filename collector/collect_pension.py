# -*- coding: utf-8 -*-
"""
연금복권720+ 수집기 (당첨번호 · 등수별 당첨 매수 · 1/2등 당첨 판매점)
--------------------------------------------------
동행복권 개편 사이트의 연금복권 결과 페이지(/pt720/result)가 쓰는 엔드포인트를 사용한다.

  GET /pt720/selectPstPt720WnList.do                      전체 회차 목록(조·1등번호·보너스번호) — 한 번에 전부
  GET /pt720/selectPstPt720WnInfo.do?srchPsltEpsd=<회차>   등수별 당첨 매수(판매점/인터넷)
  GET /wnprchsplcsrch/selectPtWnShp.do?srchWnShpRnk=1|2&srchLtEpsd=<회차>   당첨 판매점

저장: data/lotto.db
  pension_draws(round, date, band, number, bonus)
  pension_counts(round, rank, store_cnt, internet_cnt, total_cnt)     rank 8 = 보너스
  pension_stores(round, rank, seq, name, tel, region, address, shop_id, lat, lot)

실행:
  python collector/collect_pension.py            # 번호 + 없는 회차의 매수·판매점(이어받기)
  python collector/collect_pension.py draws      # 번호만 (빠름)
  python collector/collect_pension.py recent 8   # 번호 + 최근 8회차의 매수·판매점만 (주간 자동 갱신용)
연금복권 1회 = 2020-05-07, 매주 목요일 추첨.
"""

import sqlite3
import sys
import time
from pathlib import Path

import requests

ROOT = Path(__file__).resolve().parent.parent
DB_PATH = ROOT / "data" / "lotto.db"

BASE = "https://www.dhlottery.co.kr"
RESULT_PAGE = f"{BASE}/pt720/result"
STORE_HOME = f"{BASE}/wnprchsplcsrch/home"
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
DELAY = 0.4   # 정중한 간격 (빠른 대량 요청은 IP 일시 차단됨)


def make_session(referer):
    s = requests.Session()
    s.headers.update({"User-Agent": UA, "Accept-Language": "ko-KR,ko;q=0.9",
                      "X-Requested-With": "XMLHttpRequest", "Referer": referer})
    s.get(referer, headers={"User-Agent": UA}, timeout=20)
    return s


def get_json(s, url, params=None):
    """data 부분을 돌려준다. 실패 시 None (3회 재시도)."""
    for attempt in range(3):
        try:
            r = s.get(url, params=params or {}, timeout=20)
            r.raise_for_status()
            return r.json().get("data")
        except Exception as e:
            print(f"    ! 요청 실패 {params} {attempt + 1}/3: {type(e).__name__}")
            time.sleep(2 + attempt * 3)
    return None


def init_db(conn):
    conn.executescript("""
        CREATE TABLE IF NOT EXISTS pension_draws (
            round INTEGER PRIMARY KEY, date TEXT, band INTEGER, number TEXT, bonus TEXT);
        CREATE TABLE IF NOT EXISTS pension_counts (
            round INTEGER, rank INTEGER, store_cnt INTEGER, internet_cnt INTEGER, total_cnt INTEGER,
            PRIMARY KEY (round, rank));
        CREATE TABLE IF NOT EXISTS pension_stores (
            round INTEGER, rank INTEGER, seq INTEGER, name TEXT, tel TEXT, region TEXT,
            address TEXT, shop_id TEXT, lat REAL, lot REAL,
            PRIMARY KEY (round, rank, seq));
        CREATE TABLE IF NOT EXISTS pension_fetched (
            round INTEGER, kind TEXT, PRIMARY KEY (round, kind));   -- 빈 응답도 '받음'으로 기록
        CREATE INDEX IF NOT EXISTS idx_ps_shop ON pension_stores(shop_id);
    """)
    conn.commit()


def collect_draws(conn):
    s = make_session(RESULT_PAGE)
    data = get_json(s, f"{BASE}/pt720/selectPstPt720WnList.do")
    rows = (data or {}).get("result") or []
    if not rows:
        print("회차 목록을 받지 못했습니다 (사이트 점검 또는 차단).")
        return 0
    out = []
    for r in rows:
        ymd = str(r.get("psltRflYmd") or "")
        date = f"{ymd[0:4]}-{ymd[4:6]}-{ymd[6:8]}" if len(ymd) == 8 else ymd
        num = str(r.get("wnRnkVl") or "").zfill(6)
        bonus = str(r.get("bnsRnkVl") or "").zfill(6)
        try:
            band = int(r.get("wnBndNo"))
        except (TypeError, ValueError):
            continue
        out.append((int(r["psltEpsd"]), date, band, num, bonus))
    conn.executemany("INSERT OR REPLACE INTO pension_draws VALUES (?,?,?,?,?)", out)
    conn.commit()
    lo, hi = min(x[0] for x in out), max(x[0] for x in out)
    print(f"당첨번호 {len(out)}회차 저장 ({lo}~{hi}회)")
    return hi


def todo_rounds(conn, kind, rounds):
    done = {r[0] for r in conn.execute("SELECT round FROM pension_fetched WHERE kind=?", (kind,))}
    return [r for r in rounds if r not in done]


def collect_counts(conn, rounds, force=False):
    todo = rounds if force else todo_rounds(conn, "counts", rounds)
    if not todo:
        return
    print(f"[당첨 매수] 대상 {len(todo)}회차")
    s = make_session(RESULT_PAGE)
    for n, rnd in enumerate(todo, 1):
        data = get_json(s, f"{BASE}/pt720/selectPstPt720WnInfo.do", {"srchPsltEpsd": str(rnd)})
        if data is None:
            print("  응답 없음 — 중단(다음 실행 때 이어받음)")
            return
        rows = data.get("result") or []
        conn.executemany("INSERT OR REPLACE INTO pension_counts VALUES (?,?,?,?,?)", [
            (rnd, int(x["wnRnk"]), x.get("wnStoreCnt") or 0, x.get("wnInternetCnt") or 0, x.get("wnTotalCnt") or 0)
            for x in rows if x.get("wnRnk") is not None])
        if rows:
            conn.execute("INSERT OR REPLACE INTO pension_fetched VALUES (?, 'counts')", (rnd,))
        conn.commit()
        if n % 50 == 0 or n == len(todo):
            print(f"  {n}/{len(todo)} (…{rnd}회)")
        time.sleep(DELAY)


def collect_stores(conn, rounds, force=False):
    for rank in (1, 2):
        kind = f"stores{rank}"
        todo = rounds if force else todo_rounds(conn, kind, rounds)
        if not todo:
            continue
        print(f"[{rank}등 판매점] 대상 {len(todo)}회차")
        s = make_session(STORE_HOME)
        empty_run = 0
        for n, rnd in enumerate(todo, 1):
            data = get_json(s, f"{BASE}/wnprchsplcsrch/selectPtWnShp.do",
                            {"srchWnShpRnk": str(rank), "srchLtEpsd": str(rnd)})
            if data is None:
                empty_run += 1
                if empty_run >= 5:
                    print("  연속 실패 — 중단(다음 실행 때 이어받음)")
                    return
                time.sleep(DELAY)
                continue
            empty_run = 0
            items = data.get("list") or []
            conn.execute("DELETE FROM pension_stores WHERE round=? AND rank=?", (rnd, rank))
            conn.executemany("INSERT OR REPLACE INTO pension_stores VALUES (?,?,?,?,?,?,?,?,?,?)", [
                (rnd, rank, i, it.get("shpNm"), it.get("shpTelno"), it.get("region"),
                 (it.get("shpAddr") or "").strip(), it.get("ltShpId"), it.get("shpLat"), it.get("shpLot"))
                for i, it in enumerate(items, 1)])
            conn.execute("INSERT OR REPLACE INTO pension_fetched VALUES (?, ?)", (rnd, kind))
            conn.commit()
            if n % 50 == 0 or n == len(todo):
                print(f"  {rank}등 {n}/{len(todo)} (…{rnd}회, {len(items)}곳)")
            time.sleep(DELAY)


def main():
    args = sys.argv[1:]
    mode = args[0] if args else "all"
    conn = sqlite3.connect(DB_PATH, timeout=60)
    conn.execute("PRAGMA busy_timeout=60000")
    init_db(conn)
    newest = collect_draws(conn)
    if not newest or mode == "draws":
        conn.close()
        return
    if mode == "recent":
        k = int(args[1]) if len(args) > 1 else 8
        rounds = list(range(newest, max(0, newest - k), -1))
        # 최근 회차는 판매점이 며칠 뒤 확정되므로 다시 받는다
        collect_counts(conn, rounds, force=True)
        collect_stores(conn, rounds, force=True)
    else:
        rounds = list(range(newest, 0, -1))   # 최신부터
        collect_counts(conn, rounds)
        collect_stores(conn, rounds)
    n = conn.execute("SELECT COUNT(*) FROM pension_stores").fetchone()[0]
    print(f"완료! pension_draws {newest}회 / pension_stores {n}행")
    conn.close()


if __name__ == "__main__":
    main()
