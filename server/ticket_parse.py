"""Reads a travel confirmation (PDF or photo) into ticket fields for `POST /api/trips/parse-ticket`.

Text comes from whatever is installed: poppler's `pdftotext`, then pypdf / PyMuPDF / pdfplumber for PDFs, and
`tesseract` for images. A missing tool only means less gets filled in; nothing here raises on a bad file.

Parsing is plain, deterministic regex work tuned to Indian confirmations: IRCTC, Amazon Pay, ConfirmTkt and ixigo
for trains; IndiGo, Air India, Akasa, SpiceJet, Vistara and MakeMyTrip for flights; Airbnb, Booking.com, MakeMyTrip,
Agoda and Goibibo for stays; KSRTC, redBus and AbhiBus for buses.
"""

from __future__ import annotations

import datetime as _dt
import io
import os
import re
import shutil
import subprocess
import threading
from typing import Any, Callable

PDF_PAGES = 6
MAX_TEXT = 200_000
PDF_TIMEOUT = 20
OCR_TIMEOUT = 45
MAX_TITLE = 160
MAX_CONFIRMATION = 80
MAX_NOTES = 4000
MAX_PRICE = 10_000_000

# At most two extractions at once: each one is a subprocess chewing on a file of up to 15 MB.
_SLOTS = threading.BoundedSemaphore(2)


# ---------------------------------------------------------------- text extraction


def _run(args: list[str], data: bytes, timeout: int, env: dict[str, str] | None = None) -> str:
    try:
        res = subprocess.run(args, input=data, capture_output=True, timeout=timeout, check=False, env=env)
    except (OSError, subprocess.SubprocessError, ValueError):
        return ""
    if res.returncode != 0:
        return ""
    return res.stdout[: MAX_TEXT * 4].decode("utf-8", "replace")


def _pdftotext(data: bytes) -> str:
    exe = shutil.which("pdftotext")
    if not exe:
        return ""
    return _run([exe, "-layout", "-q", "-enc", "UTF-8", "-f", "1", "-l", str(PDF_PAGES), "-", "-"], data, PDF_TIMEOUT)


def _pypdf(data: bytes) -> str:
    try:
        import pypdf  # type: ignore[import-not-found]
    except ImportError:
        try:
            import PyPDF2 as pypdf  # type: ignore[import-not-found,no-redef]
        except ImportError:
            return ""
    reader = pypdf.PdfReader(io.BytesIO(data))
    return "\n".join((page.extract_text() or "") for page in list(reader.pages)[:PDF_PAGES])


def _pymupdf(data: bytes) -> str:
    try:
        import fitz  # type: ignore[import-not-found]
    except ImportError:
        return ""
    with fitz.open(stream=data, filetype="pdf") as doc:
        return "\n".join(doc[i].get_text() for i in range(min(PDF_PAGES, doc.page_count)))


def _pdfplumber(data: bytes) -> str:
    try:
        import pdfplumber  # type: ignore[import-not-found]
    except ImportError:
        return ""
    with pdfplumber.open(io.BytesIO(data)) as pdf:
        return "\n".join((page.extract_text() or "") for page in pdf.pages[:PDF_PAGES])


PDF_READERS: tuple[Callable[[bytes], str], ...] = (_pdftotext, _pypdf, _pymupdf, _pdfplumber)


def _ocr(data: bytes) -> str:
    exe = shutil.which("tesseract")
    if not exe:
        return ""
    env = {**os.environ, "OMP_THREAD_LIMIT": "1"}
    return _run([exe, "stdin", "stdout", "--psm", "3"], data, OCR_TIMEOUT, env)


def extract_text(data: bytes, kind: str) -> str:
    """The file's text ('' when nothing on this machine can read it). `kind` is a `trips.sniff_file` result."""
    if not _SLOTS.acquire(timeout=30):
        return ""
    try:
        readers: tuple[Callable[[bytes], str], ...] = PDF_READERS if kind == "pdf" else (_ocr,)
        for read in readers:
            try:
                text = read(data)
            except Exception:  # noqa: BLE001 - a broken file or library must never fail the request
                continue
            if text and text.strip():
                return text[:MAX_TEXT]
        return ""
    finally:
        _SLOTS.release()


# ---------------------------------------------------------------- dates, times, money

_MONTHS = {
    "jan": 1, "feb": 2, "mar": 3, "apr": 4, "may": 5, "jun": 6, "jul": 7, "aug": 8, "sep": 9, "oct": 10, "nov": 11,
    "dec": 12,
}
_MON = r"(Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|June?|July?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|" \
       r"Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)\.?"
_DATE_RES: tuple[tuple[re.Pattern[str], str], ...] = (
    (re.compile(r"(?<![\d-])(\d{4})-(\d{1,2})-(\d{1,2})(?![\d-])"), "ymd"),
    (re.compile(r"(?<![\w])(\d{1,2})(?:st|nd|rd|th)?[\s\-/.,]*" + _MON + r"[\s\-/.,']*(\d{4}|\d{2})(?!\d)", re.I), "dmy"),
    (re.compile(r"\b" + _MON + r"[\s\-]+(\d{1,2})(?:st|nd|rd|th)?,?[\s\-]+(\d{4})(?!\d)", re.I), "mdy"),
    (re.compile(r"(?<![\d/.:-])(\d{1,2})[/.\-](\d{1,2})[/.\-](\d{4})(?![\d/.-])"), "dmy_num"),
)
_TIME_RE = re.compile(r"(?<![\d:])(\d{1,2}):([0-5]\d)(?::[0-5]\d)?(?!\d)(?:\s*(?:hrs?|hours)\b)?(?:\s*([AaPp])\.?\s*[Mm]\b\.?)?")
_BOOKED_RE = re.compile(r"(?:book(?:ing|ed)|issue[ds]?|invoice|transaction|payment|paid|printed|generated|"
                        r"cancel+ation|refund|valid)", re.I)


def _mk_date(y: int, m: int, d: int) -> str | None:
    if y < 100:
        y += 2000
    try:
        return _dt.date(y, m, d).isoformat()
    except ValueError:
        return None


def find_dates(text: str) -> list[tuple[int, int, str]]:
    """Every date in the text as (start, end, 'YYYY-MM-DD'), in reading order, overlaps dropped."""
    found: list[tuple[int, int, str]] = []
    for rx, shape in _DATE_RES:
        for m in rx.finditer(text):
            g = m.groups()
            if shape == "ymd":
                iso = _mk_date(int(g[0]), int(g[1]), int(g[2]))
            elif shape == "dmy":
                iso = _mk_date(int(g[2]), _MONTHS[g[1][:3].lower()], int(g[0]))
            elif shape == "mdy":
                iso = _mk_date(int(g[2]), _MONTHS[g[0][:3].lower()], int(g[1]))
            else:
                iso = _mk_date(int(g[2]), int(g[1]), int(g[0]))
            if iso and 2000 <= int(iso[:4]) <= 2100:
                found.append((m.start(), m.end(), iso))
    found.sort()
    out: list[tuple[int, int, str]] = []
    for item in found:
        if out and item[0] < out[-1][1]:
            continue
        out.append(item)
    return out


def _time(m: re.Match[str]) -> str | None:
    hh, mm, ampm = int(m.group(1)), int(m.group(2)), (m.group(3) or "").lower()
    if ampm:
        if not 1 <= hh <= 12:
            return None
        hh = hh % 12 + (12 if ampm == "p" else 0)
    if hh > 23:
        return None
    return f"{hh:02d}:{mm:02d}"


_GAP_AFTER = re.compile(r"[\s,|·•\-–]{0,8}(?:at\s+|@\s*)?$", re.I)


def _when_after(text: str, labels: list[str], window: int = 100) -> list[tuple[str, str | None]]:
    """(date, time or None) for each label occurrence that is followed by a date, in label priority order."""
    out: list[tuple[str, str | None]] = []
    for label in labels:
        for lm in re.finditer(label, text, re.I):
            seg_start = lm.end()
            seg = text[seg_start:seg_start + window]
            dates = find_dates(seg)
            if not dates:
                continue
            ds, de, iso = dates[0]
            before = seg[:ds]
            t = None
            # A time just before the date ("06:15, 20 Dec") or just after it ("20 Dec 2026 | 06:15").
            for tm in _TIME_RE.finditer(before):
                t = _time(tm) or t
            if t is None:
                after = seg[de:de + 30]
                for tm in _TIME_RE.finditer(after):
                    if _GAP_AFTER.fullmatch(after[:tm.start()]) or not after[:tm.start()].strip(" ,|·•-–\n"):
                        t = _time(tm)
                    break
            if t is None:
                t = _time_below(text, seg_start + ds)
            out.append((iso, t))
    return out


def _time_below(text: str, pos: int) -> str | None:
    """A time printed right under a date, in the same column (Airbnb's "Thu, Feb 25 / 3:00 PM")."""
    line_start = text.rfind("\n", 0, pos) + 1
    col = pos - line_start
    nl = text.find("\n", pos)
    if nl < 0:
        return None
    below = text[nl + 1:].split("\n", 1)[0]
    for tm in _TIME_RE.finditer(below):
        if abs(tm.start() - col) <= 6:
            return _time(tm)
    return None


def _time_after(text: str, labels: list[str], window: int = 40) -> str | None:
    for label in labels:
        for lm in re.finditer(label, text, re.I):
            seg = text[lm.end():lm.end() + window]
            if find_dates(seg[:12]):
                continue
            tm = _TIME_RE.search(seg)
            if tm and not seg[:tm.start()].strip(" :*-\t\n").strip():
                t = _time(tm)
                if t:
                    return t
    return None


def _stamp(day: str, t: str | None) -> str:
    return f"{day}T{t}" if t else day


def _pick_when(cands: list[tuple[str, str | None]]) -> tuple[str, str | None] | None:
    if not cands:
        return None
    day, t = cands[0]
    if t is None:
        t = next((x for d, x in cands if d == day and x), None)
    return day, t


def _first_plain_date(text: str) -> str | None:
    """The first date that isn't a booking, payment or invoice date."""
    for start, _, iso in find_dates(text):
        line_start = text.rfind("\n", 0, start) + 1
        if not _BOOKED_RE.search(text[max(line_start, start - 40):start]):
            return iso
    return None


_AMOUNT = r"(\d[\d,]*(?:\.\d{1,2})?)"
_CURRENCY = r"(?:₹|Rs\.?|INR|`)"


def _money(raw: str) -> float | None:
    try:
        v = round(float(raw.replace(",", "")), 2)
    except ValueError:
        return None
    return v if 0 < v <= MAX_PRICE else None


def _price(text: str, labels: list[str]) -> float | None:
    for label in labels:
        for lm in re.finditer(label, text, re.I):
            seg = text[lm.end():lm.end() + 90]
            m = re.match(r"[^\d₹]{0,60}?" + _CURRENCY + r"\s*" + _AMOUNT, seg) or \
                re.match(r"[\s:=\-*]*" + _CURRENCY + r"?\s*" + _AMOUNT + r"(?![\d/:-])", seg)
            if m:
                v = _money(m.group(1))
                if v is not None:
                    return v
    amounts = [v for v in (_money(m.group(1)) for m in re.finditer(_CURRENCY + r"\s*" + _AMOUNT, text)) if v]
    return max(amounts) if amounts else None


_TOTAL_LABELS = [
    r"Total\s*Fare(?:\s*\(all\s*inclusive\))?", r"Grand\s*Total", r"Total\s*Amount(?:\s*Paid)?", r"Amount\s*Paid",
    r"Total\s*Paid", r"You\s*paid", r"Total\s*(?:Price|Cost|Charges?)", r"Total\s*\((?:INR|₹)\)", r"Net\s*Amount",
    r"Amount\s*(?:Payable|Charged)", r"\bTotal\b",
]


# ---------------------------------------------------------------- shared helpers


def _after(text: str, labels: list[str], value: str, window: int = 80, flags: int = 0,
           reject: Callable[[str], bool] | None = None) -> str | None:
    rx = re.compile(value, flags)
    for label in labels:
        for lm in re.finditer(label, text, re.I):
            for vm in rx.finditer(text, lm.end(), min(len(text), lm.end() + window)):
                v = vm.group(1)
                if reject is None or not reject(v):
                    return v
    return None


def _rest_of_line(text: str, labels: list[str], limit: int = 100) -> str | None:
    for label in labels:
        for lm in re.finditer(label, text, re.I):
            line = text[lm.end():].split("\n", 1)[0]
            cell = re.split(r"\s{3,}|\t", line.strip(" :-–|\t"), maxsplit=1)[0].strip(" ,.-–|")
            if 2 <= len(cell) <= limit and re.search(r"[A-Za-z]", cell):
                return cell
    return None


def _tidy_name(name: str) -> str:
    name = re.sub(r"\s+", " ", name).strip(" -–/,.")
    return name.title() if name.isupper() and len(name) > 3 else name


def _human_day(iso: str) -> str:
    d = _dt.date.fromisoformat(iso)
    return f"{d.day} {d.strftime('%b')} {d.year}"


def _score(text: str, signals: list[tuple[str, int]]) -> int:
    return sum(w for rx, w in signals if re.search(rx, text, re.I))


_SIGNALS: dict[str, list[tuple[str, int]]] = {
    "train": [
        (r"\birctc\b", 4), (r"electronic\s+reservation\s+slip", 4), (r"\bconfirmtkt\b", 3), (r"ixigo\s+trains", 3),
        (r"\btrain\s*(?:no|number|name|details)", 3), (r"\bindian\s+railways?\b", 3), (r"\bcoach\b", 1),
        (r"\bberth\b", 1), (r"\bchair\s+car\b", 1), (r"\b(?:ac\s+)?[23]\s*tier\b", 1), (r"\bquota\b", 1),
        (r"\b(?:CNF|RAC|[A-Z]{0,2}WL)/", 2), (r"\bdate\s+of\s+journey\b", 1), (r"\bboarding\s+(?:station|at)\b", 1),
    ],
    "flight": [
        (r"\bindigo\b", 4), (r"\bair\s*india\b", 4), (r"\bakasa\b", 4), (r"\bspicejet\b", 4), (r"\bvistara\b", 4),
        (r"\bair\s*asia\b", 3), (r"\bboarding\s+pass\b", 2), (r"\bflights?\b", 2), (r"\bairlines?\b", 2),
        (r"\bairport\b", 1), (r"\bterminal\b", 1), (r"\bbaggage\b", 1), (r"\bcabin\b", 1), (r"\bweb\s*check", 1),
        (r"\b(?:6E|QP|SG|UK|AI|IX|I5)[\s-]?\d{2,4}\b", 2),
    ],
    "stay": [
        (r"\bairbnb\b", 4), (r"booking\.com", 4), (r"\bagoda\b", 4), (r"\boyo\b", 3), (r"\bcheck[\s-]?in\b", 2),
        (r"\bcheck[\s-]?out\b", 2), (r"\bhotels?\b", 1), (r"\bnights?\b", 1), (r"\bguests?\b", 1), (r"\bhost\b", 1),
        (r"\bresort\b", 1), (r"\bhome\s?stay\b", 1), (r"\broom\b", 1), (r"\bproperty\b", 1), (r"\bHM[A-Z0-9]{8}\b", 3),
    ],
    "bus": [
        (r"\bredbus\b", 4), (r"\babhibus\b", 4), (r"\bksrtc\b", 4), (r"\b(?:ts|ap|ms|k|g|u|h|rs|pep)rtc\b", 3),
        (r"\bstate\s+road\s+transport\b", 3), (r"\bbus\b", 2), (r"\bboarding\s+point\b", 2),
        (r"\bdropping\s+point\b", 2), (r"\boperator\b", 1), (r"\btravels\b", 1), (r"\bseat\s*(?:no|number)s?\b", 1),
    ],
}


def classify(text: str) -> str | None:
    scores = {kind: _score(text, sig) for kind, sig in _SIGNALS.items()}
    kind = max(scores, key=lambda k: scores[k])
    return kind if scores[kind] >= 3 else None


# ---------------------------------------------------------------- trains

_NOT_STATIONS = {
    "CC", "EC", "EA", "EV", "SL", "FC", "GN", "TQ", "PT", "LD", "SS", "HP", "DF", "HO", "PH", "YU", "RAC", "CNF",
    "WL", "GST", "ERS", "HRS", "INR", "UTS", "ATVM", "VRM", "SMS", "TDR", "FIR", "RPF", "GRP", "IT", "NCH", "PNR", "PG",
    "IRCTC", "IR", "ID", "AC", "VS", "CGST", "SGST", "IGST", "PNRS",
}
_STATION_RE = re.compile(r"[A-Za-z][A-Za-z .'-]{1,40}?\s*\(([A-Z]{2,5})\)")
_TRAIN_CLASS_RE = re.compile(
    r"\b((?:AC\s+)?(?:First\s+Class|2\s*Tier|3\s*Tier|3\s*Economy|Chair\s+Car)|Sleeper(?:\s+Class)?|Second\s+Sitting|"
    r"Executive\s+(?:Chair\s+Car|Class|Anubhuti)|Vistadome[\w ]*?)\s*\((1A|2A|3A|3E|CC|EC|EA|SL|2S|FC|EV|VS)\)", re.I)
_SEAT_RE = re.compile(r"\b(CNF|RAC|RLWL|PQWL|GNWL|TQWL|RSWL|NOSB|WL)/([A-Z0-9]{1,4})(?:/(\d{1,3}))?(?:/([A-Z]{2,12}))?")


def _route_codes(text: str) -> list[str]:
    codes: list[str] = []
    for m in _STATION_RE.finditer(text):
        code = m.group(1)
        if code not in _NOT_STATIONS and code not in codes:
            codes.append(code)
    if len(codes) < 2:
        m = re.search(r"\b([A-Z]{2,5})\s*(?:→|->|⇒|\bto\b)\s*([A-Z]{2,5})\b", text)
        if m and not ({m.group(1), m.group(2)} & _NOT_STATIONS):
            codes = [m.group(1), m.group(2)]
    return codes


def _train(text: str) -> dict[str, Any]:
    f: dict[str, Any] = {"type": "train"}
    pnr = _after(text, [r"\bPNR(?:\s*(?:No\.?|Number))?"], r"(?<!\d)(\d{10})(?!\d)", 220)
    if pnr:
        f["confirmation"] = pnr
    number = name = None
    m = re.search(r"Train\s*(?:No\.?|Number)?\s*(?:[&/]\s*Name)?\s*[:\-]\s*(\d{5})\s*[/\-–:]?\s*"
                  r"([A-Za-z][A-Za-z0-9 .'&()-]*?[A-Za-z.)])(?=\s{2,}|\s*\n|\s*$|\s*\|)", text, re.I | re.M)
    if not m:
        m = re.search(r"(?<![\d/])(\d{5})\s*[/\-–]\s*([A-Za-z][A-Za-z0-9 .'&()-]*?[A-Za-z.)])(?=\s{2,}|\s*\n|\s*$|\s*\|)",
                      text, re.M)
    if m:
        number, name = m.group(1), _tidy_name(m.group(2))
    codes = _route_codes(text)
    route = f"{codes[0]} → {codes[-1]}" if len(codes) >= 2 else None
    head = " ".join(x for x in (number, name) if x) or "Train"
    f["title"] = f"{head} · {route}" if route else head

    when = _pick_when(_when_after(text, [
        r"\bDeparture\b", r"\bBoarding\s*(?:Date|Time)\b", r"\bDate\s*of\s*Journey\b", r"\bJourney\s*Date\b",
        r"\bStart\s*Date\b", r"\bDep(?:arts?|\.)\s",
    ]))
    if when:
        day, t = when
        f["starts_at"] = _stamp(day, t or _time_after(text, [r"\bDeparture\b", r"\bDep(?:arts?|\.)\s"]))
    price = _price(text, _TOTAL_LABELS + [r"Ticket\s*Fare"])
    if price is not None:
        f["price"] = price

    notes: list[str] = []
    cm = _TRAIN_CLASS_RE.search(text)
    if cm:
        label = re.sub(r"\s+", " ", cm.group(1)).strip()
        notes.append(f"Class: {label} ({cm.group(2).upper()})")
    seats: list[str] = []
    statuses: list[str] = []
    for line in text.splitlines():
        hits = list(_SEAT_RE.finditer(line))
        if not hits:
            continue
        s = hits[-1]  # the current status is the last column
        status = s.group(1)
        if status == "CNF":
            seat = "/".join(x for x in (s.group(2), s.group(3)) if x)
            if s.group(4):
                seat += f" {s.group(4)}"
        else:
            seat = f"{status} {s.group(2)}" + (f"/{s.group(3)}" if s.group(3) else "")
        if seat not in seats:  # without -layout the booking and current status land on lines of their own
            seats.append(seat)
        if status not in statuses:
            statuses.append(status)
    if seats:
        tail = f" ({', '.join(statuses)})" if statuses == ["CNF"] or len(statuses) > 1 else ""
        notes.append(f"Seats: {', '.join(seats)}{tail}")
    arrival = _pick_when(_when_after(text, [r"\bArrival\b"]))
    if arrival and arrival[1]:
        notes.append(f"Arrives {_human_day(arrival[0])} · {arrival[1]}")
    if notes:
        f["notes"] = "\n".join(notes)
    return f


# ---------------------------------------------------------------- flights

_AIRLINES = {
    "6E": "IndiGo", "AI": "Air India", "QP": "Akasa Air", "SG": "SpiceJet", "UK": "Vistara", "IX": "Air India Express",
    "I5": "AIX Connect", "G8": "Go First", "9I": "Alliance Air", "S5": "Star Air", "2T": "TruJet", "OG": "Fly91",
}
_IATA = set("""
BLR DEL BOM MAA CCU HYD COK GOI GOX PNQ AMD JAI UDR IXC IXB IXZ TRV IXE IXM CJB VNS LKO PAT GAU SXR IXL ATQ DED BBI
RPR NAG IDR BHO VTZ VGA TIR IXA DIB IMF IXR JDH BDQ STV IXU TRZ CNN HBX MYQ IXG KQH JLR GWL AGR DHM KUU IXJ IXS IXD
GOP DBR AYJ RJA TCR IXY BHJ PBD JGA HSR NMI SAG DXB AUH SHJ DOH MCT BAH KWI RUH JED SIN BKK HKT KUL DPS CMB MLE KTM
LHR CDG FRA AMS IST ZRH JFK EWR SFO LAX YYZ SYD MEL NRT HND ICN HKG
""".split())
_PNR_STOP = {
    "STATUS", "NUMBER", "TICKET", "FLIGHT", "DETAIL", "AIRWAY", "INDIGO", "BOOKED", "ADULTS", "ACTIVE", "CHANGE",
    "AMOUNT", "ONWARD", "RETURN", "SECTOR", "PERSON", "TRAVEL", "DEPART", "ARRIVE", "ORIGIN", "GUESTS", "HOTELS",
    "BOOKING", "AKASA", "AIRASI", "CANCEL", "REFUND", "SERIAL", "CODE", "VISTAR", "TRIPID",
}
_FLIGHT_NO_RE = re.compile(r"\b(6E|AI|QP|SG|UK|IX|I5|G8|9I|S5|2T|OG)\s?-?\s?(\d{2,4})\b")


def _air_route(text: str) -> list[str]:
    for m in re.finditer(r"\b([A-Z]{3})\s*(→|->|⇒|–|—|-|✈|>|\bto\b)\s*([A-Z]{3})\b", text):
        a, arrow, b = m.group(1), m.group(2), m.group(3)
        if a == b:
            continue
        if (a in _IATA and b in _IATA) or (arrow not in ("-", "–", "—") and (a in _IATA or b in _IATA)):
            return [a, b]
    codes: list[str] = []
    for m in re.finditer(r"\(([A-Z]{3})\)", text):
        if m.group(1) in _IATA and m.group(1) not in codes:
            codes.append(m.group(1))
    if len(codes) >= 2:
        return codes[:2]
    for m in re.finditer(r"\b([A-Z]{3})\b", text):
        if m.group(1) in _IATA and m.group(1) not in codes:
            codes.append(m.group(1))
        if len(codes) == 2:
            return codes
    return []


def _flight(text: str) -> dict[str, Any]:
    f: dict[str, Any] = {"type": "flight"}
    pnr = _after(text, [r"\bAirline\s*PNR\b", r"\bPNR(?:\s*(?:No\.?|Number|Code))?\b", r"Booking\s*Ref(?:erence)?",
                        r"Confirmation\s*(?:No\.?|Number|Code)?"],
                 r"\b((?=[A-Z0-9]{6}\b)(?=[A-Z0-9]*[A-Z])[A-Z0-9]{6})\b", 60, reject=lambda v: v in _PNR_STOP)
    if pnr:
        f["confirmation"] = pnr
    fm = _FLIGHT_NO_RE.search(text)
    airline = None
    if fm:
        airline = _AIRLINES.get(fm.group(1))
    else:
        for code, brand in _AIRLINES.items():
            if re.search(r"\b" + re.escape(brand) + r"\b", text, re.I):
                airline = brand
                break
    codes = _air_route(text)
    route = f"{codes[0]} → {codes[1]}" if len(codes) == 2 else None
    head = " ".join(x for x in (airline, f"{fm.group(1)} {fm.group(2)}" if fm else None) if x) or "Flight"
    f["title"] = f"{head} · {route}" if route else head

    labels = [r"\bDepart(?:ure|s|ing)?\b", r"\bDep\.?\s", r"\bFlight\s*Date\b", r"\bTravel\s*Date\b",
              r"\bDate\s*of\s*(?:Journey|Travel)\b", r"\bOnward\b"]
    when = _pick_when(_when_after(text, labels))
    day = when[0] if when else _first_plain_date(text)
    if day:
        t = (when[1] if when else None) or _time_after(text, [r"\bDepart(?:ure|s|ing)?(?:\s*Time)?\b", r"\bDep\.?\s*Time\b",
                                                              r"\bSTD\b"])
        if t is None and fm:
            tm = _TIME_RE.search(text, fm.end(), fm.end() + 200)
            t = _time(tm) if tm else None
        f["starts_at"] = _stamp(day, t)
    price = _price(text, _TOTAL_LABELS)
    if price is not None:
        f["price"] = price
    notes: list[str] = []
    seat = re.search(r"\bSeat(?:\s*No\.?)?\s*[:\-]?\s*(\d{1,2}[A-K])\b", text, re.I)
    if seat:
        notes.append(f"Seat {seat.group(1).upper()}")
    term = re.search(r"\bTerminal\s*[:\-]?\s*(T?\d[A-Z]?)\b", text, re.I)
    if term:
        notes.append(f"Terminal {term.group(1).upper().lstrip('T')}")
    bag = re.search(r"\b(?:Check[\s-]?in\s*)?Baggage\s*[:\-]?\s*(\d{1,2}\s*kg)", text, re.I)
    if bag:
        notes.append(f"Baggage {bag.group(1).replace(' ', '')}")
    if notes:
        f["notes"] = " · ".join(notes)
    return f


# ---------------------------------------------------------------- stays

_STAY_BRANDS = (("airbnb", "Airbnb"), ("booking.com", "Booking.com"), ("agoda", "Agoda"), ("goibibo", "Goibibo"),
                ("makemytrip", "MakeMyTrip"), ("oyo", "OYO"))
_LODGING_RE = re.compile(r"\b(Hotel|Resort|Villa|Home\s?stay|Inn|Residency|Suites?|Retreat|Cottage|Hostel|Lodge|"
                         r"Palace|Haveli|Bungalow|Apartment|Studio|Farm\s?stay|Camp|Stays?)\b", re.I)
_STAY_LABEL_RE = re.compile(r"check|confirm|booking|reservation|total|guest|night|address|phone|price|paid|date", re.I)


def _stay_name(text: str) -> str | None:
    name = _rest_of_line(text, [
        r"\b(?:Property|Hotel|Accommodation|Listing)\s*(?:Name)?\s*[:\-]", r"\bYour\s+(?:stay|reservation|booking)\s+at\b",
        r"\bReservation\s+at\b", r"\bYou(?:'|’)re\s+staying\s+at\b", r"\bStay(?:ing)?\s+at\b",
    ])
    if name:
        return _tidy_name(name)
    for raw in text.splitlines():
        line = re.split(r"\s{3,}|\t", raw.strip(), maxsplit=1)[0].strip()
        if 3 <= len(line) <= 80 and _LODGING_RE.search(line) and not _STAY_LABEL_RE.search(line) \
                and len(re.findall(r"\d", line)) <= 3:
            return _tidy_name(line)
    return None


def _stay(text: str) -> dict[str, Any]:
    f: dict[str, Any] = {"type": "stay"}
    hm = re.search(r"\b(HM[A-Z0-9]{8})\b", text)
    code = hm.group(1) if hm else _after(
        text, [r"Confirmation\s*(?:code|number|no\.?|#)", r"Reservation\s*(?:code|number|no\.?|ID|#)",
               r"Booking\s*(?:ID|number|no\.?|reference|ref\.?|#)", r"Itinerary\s*(?:ID|number|no\.?)"],
        r"(?<![\w.])([A-Za-z0-9][A-Za-z0-9.\-]{4,24}[A-Za-z0-9])(?![\w])", 60,
        reject=lambda v: not re.search(r"\d", v))
    if code:
        f["confirmation"] = code
    brand = next((label for key, label in _STAY_BRANDS if key in text.lower()), None)
    name = _stay_name(text)
    f["title"] = name or (f"{brand} stay" if brand else "Stay")

    check_in = _pick_when(_when_after(text, [r"\bCheck[\s-]?in(?:\s*(?:date|time))?\b", r"\bArrival(?:\s*date)?\b"]))
    if check_in:
        t = check_in[1] or _time_after(text, [r"\bCheck[\s-]?in\s*(?:time|from|after)?\b"])
        f["starts_at"] = _stamp(check_in[0], t)
    else:
        day = _first_plain_date(text)
        if day:
            f["starts_at"] = day
    price = _price(text, _TOTAL_LABELS)
    if price is not None:
        f["price"] = price

    notes: list[str] = []
    start = f.get("starts_at", "")[:10]
    outs = []
    for lm in re.finditer(r"\bCheck[\s-]?out(?:\s*(?:date|time))?\b", text, re.I):
        outs += [iso for _, _, iso in find_dates(text[lm.end():lm.end() + 140])]
    out_day = next((d for d in outs if not start or d > start), None)
    if out_day:
        notes.append(f"Check-out {_human_day(out_day)}")
    nights = re.search(r"\b(\d{1,2})\s*nights?\b", text, re.I)
    if nights:
        notes.append(f"{int(nights.group(1))} night{'s' if int(nights.group(1)) != 1 else ''}")
    guests = re.search(r"\b(\d{1,2})\s*(?:guests?|adults?)\b", text, re.I)
    if guests:
        notes.append(f"{int(guests.group(1))} guest{'s' if int(guests.group(1)) != 1 else ''}")
    if brand and name:
        notes.append(f"via {brand}")
    if notes:
        f["notes"] = " · ".join(notes)
    return f


# ---------------------------------------------------------------- buses

_BUS_BRANDS = (("ksrtc", "KSRTC"), ("karnataka state road transport", "KSRTC"), ("tsrtc", "TSRTC"), ("apsrtc", "APSRTC"),
               ("msrtc", "MSRTC"), ("redbus", "redBus"), ("abhibus", "AbhiBus"))
_PLACE = r"[A-Z][A-Za-z.]+(?: [A-Z][A-Za-z.]+){0,2}"


def _bus(text: str) -> dict[str, Any]:
    f: dict[str, Any] = {"type": "bus"}
    code = _after(text, [r"\bPNR(?:\s*(?:No\.?|Number))?", r"\bTicket\s*(?:No\.?|Number|#|ID)", r"\bTIN\b",
                         r"\bBooking\s*(?:ID|No\.?|Reference)"],
                  r"(?<![\w-])([A-Za-z0-9][A-Za-z0-9\-]{4,24})(?![\w-])", 60, reject=lambda v: not re.search(r"\d", v))
    if code:
        f["confirmation"] = code
    operator = _rest_of_line(text, [r"\b(?:Bus\s*)?Operator\s*(?:Name)?\s*[:\-]", r"\bTravels?\s*Name\s*[:\-]",
                                    r"\bService\s*Name\s*[:\-]"], 60)
    if not operator:
        operator = next((label for key, label in _BUS_BRANDS if key in text.lower()), None)
    m = re.search(r"\bFrom\s*[:\-]?\s*(" + _PLACE + r")\s+To\s*[:\-]?\s*(" + _PLACE + r")\b", text) or \
        re.search(r"\bSource\s*[:\-]\s*(" + _PLACE + r")[\s\S]{0,80}?\bDestination\s*[:\-]\s*(" + _PLACE + r")\b", text) or \
        re.search(r"\b(" + _PLACE + r")\s*(?:→|->|⇒|–| - )\s*(" + _PLACE + r")\b", text)
    route = f"{m.group(1).strip()} → {m.group(2).strip()}" if m else None
    head = _tidy_name(operator) if operator else "Bus"
    f["title"] = f"{head} · {route}" if route else head

    labels = [r"\bDeparture(?:\s*(?:Date|Time))?\b", r"\bDate\s*of\s*Journey\b", r"\bJourney\s*Date\b",
              r"\bTravel\s*Date\b", r"\bBoarding\s*Time\b", r"\bDep\.?\s*Time\b", r"\bReporting\s*Time\b"]
    when = _pick_when(_when_after(text, labels))
    day = when[0] if when else _first_plain_date(text)
    if day:
        t = (when[1] if when else None) or _time_after(text, [r"\bDeparture\s*Time\b", r"\bDep\.?\s*Time\b",
                                                              r"\bBoarding\s*Time\b", r"\bDeparture\b"])
        f["starts_at"] = _stamp(day, t)
    price = _price(text, _TOTAL_LABELS + [r"\bFare\b"])
    if price is not None:
        f["price"] = price
    notes: list[str] = []
    seats = re.search(r"\bSeats?\s*(?:No\.?\s*(?:\(s\)|s)?|Numbers?|\(s\))?\s*[:\-]\s*([A-Z0-9]{1,4}(?:\s*,\s*[A-Z0-9]{1,4})*)", text, re.I)
    if seats:
        listed = re.sub(r"\s*,\s*", ", ", seats.group(1).upper())
        notes.append(f"Seats: {listed}")
    board = _rest_of_line(text, [r"\bBoarding\s*Point\s*[:\-]"], 80)
    if board:
        notes.append(f"Boarding: {board}")
    kind = _rest_of_line(text, [r"\b(?:Bus|Service|Coach)\s*Type\s*[:\-]"], 60)
    if kind:
        notes.append(kind)
    if notes:
        f["notes"] = "\n".join(notes)
    return f


# ---------------------------------------------------------------- entry point

_PARSERS: dict[str, Callable[[str], dict[str, Any]]] = {"train": _train, "flight": _flight, "stay": _stay, "bus": _bus}


def _generic(text: str) -> dict[str, Any]:
    f: dict[str, Any] = {}
    code = _after(text, [r"\bPNR(?:\s*(?:No\.?|Number))?", r"Booking\s*(?:ID|Ref(?:erence)?|Number|No\.?)",
                         r"Confirmation\s*(?:code|number|no\.?)?"],
                  r"(?<![\w.])([A-Za-z0-9][A-Za-z0-9.\-]{4,24}[A-Za-z0-9])(?![\w])", 60,
                  reject=lambda v: not re.search(r"\d", v))
    if code:
        f["confirmation"] = code
    day = _first_plain_date(text)
    if day:
        f["starts_at"] = day
    price = _price(text, _TOTAL_LABELS)
    if price is not None:
        f["price"] = price
    return f


def _clip(fields: dict[str, Any]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for key, limit in (("type", 20), ("title", MAX_TITLE), ("confirmation", MAX_CONFIRMATION), ("starts_at", 16),
                       ("notes", MAX_NOTES)):
        v = fields.get(key)
        if isinstance(v, str) and v.strip():
            out[key] = v.strip()[:limit]
    if isinstance(fields.get("price"), (int, float)) and fields["price"] > 0:
        out["price"] = round(float(fields["price"]), 2)
    return out


def parse_text(text: str) -> dict[str, Any]:
    """`{"fields": {...only what was found}, "matched": bool}` for a confirmation's text."""
    text = (text or "")[:MAX_TEXT].replace("\r", "").replace("\u00a0", " ").replace("\u202f", " ").replace("\x0c", "\n")
    if not text.strip():
        return {"fields": {}, "matched": False}
    kind = classify(text)
    try:
        fields = _PARSERS[kind](text) if kind else _generic(text)
    except Exception:  # noqa: BLE001 - a pattern we didn't foresee must not fail the upload
        fields = {"type": kind} if kind else {}
    fields = _clip(fields)
    matched = kind is not None and any(k in fields for k in ("confirmation", "starts_at", "price"))
    return {"fields": fields, "matched": matched}
