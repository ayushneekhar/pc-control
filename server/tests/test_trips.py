"""Shared Trips scrapbook: store, per-person rules, tickets & bookings with attachments, surprise (hidden) trips,
photos, and the HTTP surface for both `ayush` (admin) and `amrita` (member)."""

from __future__ import annotations

import os
import shutil
import sqlite3
import stat
import sys
import tempfile
import unittest
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import auth_users  # noqa: E402
import pcapi  # noqa: E402
import places  # noqa: E402
import ticket_parse  # noqa: E402
import trips  # noqa: E402
import test_places as tp  # noqa: E402

PDF = b"%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n"
PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 32


# ---------------------------------------------------------------- parse-ticket fixtures
# Text as `pdftotext -layout` prints real confirmations (names, numbers and PNRs changed).

IRCTC_ERS = """
                                             Electronic Reservation Slip (ERS)

              Booked From                                                                                                   To

            Yesvantpur Jn (YPR)                            Yesvantpur Jn (YPR)                                       Udupi (UD)
     Start Date* 25-Feb-2027                        Departure* --:-- 25-Feb-2027                         Arrival* --:-- 25-Feb-2027
                     PNR                                      Train No./Name                                              Class
              4417730192                            20646/Mao Vandebharat                                     AC Chair Car (CC)
                   Quota                                            Distance                                       Booking Date
               General (GN)                                          494 KM                              30-Dec-2026 13:46:26 HRS
Passenger Details
# Name                             Age       Gender            Food Choice                  Booking Status                   Current Status
1 Passenger One                     23       FEMALE                   Veg                    CNF/C3/1/WS                     CNF/C3/1/WS
2 Passenger Two                     26        MALE                    Veg                    CNF/C3/2/NC                      CNF/C3/2/NC
Acronyms:        RLWL:REMOTE LOCATION WAITLIST                PQWL:POOLED QUOTA WAITLIST                   RSWL:ROAD-SIDE WAITLIST

Transaction ID: 100007080887766
Payment Details
Ticket fare                                       \u20b9 2162.00

Catering Charges                                  \u20b9 858.00

IRCTC Convenience Fee (Incl. of GST)              \u20b9 35.40

Total Fare (all inclusive)                        \u20b9 3056.30
  This ticket is booked on a personal User ID, its sale/purchase is an offence u/s 143 of the Railways Act,1989.
    Trade Centre, Nauroji Nagar, New Delhi- 110029, after filing TDR online within prescribed time for claiming refund.
                    Contact us on: - care@irctc.co.in OR 24*7 Hrs Customer Support at 14646 OR 0755-6610661, 0755-4090600
"""

AMAZON_TRAIN = """
amazon pay
Train Ticket Booking Confirmed
Booking ID: 402-1234567-7654321
PNR: 4521987630
Train No. & Name: 12965 / UDAIPUR CITY EXP
From: Bandra Terminus (BDTS)    To: Udaipur City (UDZ)
Departure: 20 Dec 2026, 06:15 PM
Arrival: 21 Dec 2026, 09:40 AM
Class: Sleeper (SL)   Quota: General
Passenger 1   A N   26 M   CNF/S5/32/LB
Passenger 2   B N   23 F   CNF/S5/35/LB
Booked on 14 Nov 2026
Base Fare                  Rs. 1,240.00
Convenience Fee            Rs. 23.60
Total Amount Paid          Rs. 1,263.60
"""

AIRBNB = """
airbnb
Your booking is confirmed! You're going to Udupi.
Seaside Cottage near Malpe Beach
Entire cottage hosted by Ravi
Check-in                        Checkout
Thu, Feb 25, 2027               Sun, Feb 28, 2027
3:00 PM                         11:00 AM
Guests
2 guests
Confirmation code
HMXK4P2ZQ9
\u20b97,500.00 x 3 nights          \u20b922,500.00
Cleaning fee                  \u20b91,200.00
Total (INR)                   \u20b926,820.50
"""

INDIGO = """
IndiGo
Booking Confirmation
PNR/Booking Ref.: K7XM2P
Booking Date: 01 Dec 2026
Flight      Date              Departure          Arrival
6E 2134     Sun, 20 Dec 2026  BLR 06:15  T1      DEL 09:05  T1
Bengaluru (BLR) \u2192 Delhi (DEL)
Passenger: Mr A N   Seat: 14C
Check-in Baggage: 15 kg
Airfare Charges         \u20b9 4,820
Total Amount           \u20b9 5,312
"""

REDBUS = """
redBus
Ticket Confirmed
TIN: TT9X42715831
Operator: VRL Travels
From: Bengaluru To: Mangaluru
Date of Journey: 24-02-2027
Departure Time: 22:30
Boarding Point: Anand Rao Circle
Seat No(s): 12, 13
Total Fare: Rs 1,800.00
"""


def text_pdf(lines):
    """A real one-page PDF with these lines in Helvetica, for the pdftotext round trip."""
    esc = [ln.replace("\\\\", "\\\\\\\\").replace("(", "\\\\(").replace(")", "\\\\)") for ln in lines]
    stream = ("BT /F1 11 Tf 40 800 Td 14 TL " + " ".join(f"({ln}) '" for ln in esc) + " ET").encode("latin-1")
    objs = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
        b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"\nendstream",
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    out = bytearray(b"%PDF-1.4\n")
    offsets = []
    for i, body in enumerate(objs, 1):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % i + body + b"\nendobj\n"
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
    out += b"".join(b"%010d 00000 n \n" % o for o in offsets)
    out += b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objs) + 1, xref)
    return bytes(out)


def parts(name, data, ctype="application/octet-stream", **fields):
    out = [places.UploadPart(k, None, "", str(v).encode()) for k, v in fields.items()]
    out.append(places.UploadPart("file", name, ctype, data))
    return out


class _Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "state", "places.db")
        self.now = [1_760_000_000.0]
        self.principal = [tp.AYUSH]
        self.svc = self.open()
        self.store = self.svc.store

    def open(self):
        store = trips.TripsStore(self.db_path, clock=lambda: self.now[0])
        self.addCleanup(store.close)
        return trips.TripsService(store=store, clock=lambda: self.now[0], principal_fn=lambda: self.principal[0])

    def as_(self, who):
        self.principal[0] = tp.AYUSH if who == "ayush" else tp.AMRITA

    def call(self, method, path="", body=None, **qs):
        return self.svc.route(method, "/api/trips" + path, body, {k: [str(v)] for k, v in qs.items()})

    def add(self, title="Udaipur", **kw):
        code, res = self.call("POST", "", {"title": title, **kw})
        self.assertEqual(code, 201, res)
        return res["trip"]

    def patch(self, tid, **body):
        code, res = self.call("PATCH", f"/{tid}", body)
        self.assertEqual(code, 200, res)
        return res["trip"]

    def ticket(self, tid, title="Shatabdi", **kw):
        code, res = self.call("POST", f"/{tid}/tickets", {"title": title, **kw})
        self.assertEqual(code, 201, res)
        return res["ticket"]

    def files(self):
        d = self.store.files_dir
        return sorted(os.listdir(d)) if os.path.isdir(d) else []


class StoreTests(_Base):
    def test_lives_in_the_places_database(self):
        self.assertEqual(stat.S_IMODE(os.stat(self.db_path).st_mode), 0o600)
        with mock.patch.dict(os.environ, {"PCAPI_PLACES_DB": "/x/y/places.db"}):
            self.assertEqual(trips.default_db_path(), "/x/y/places.db")
        state = os.path.dirname(self.db_path)
        self.assertEqual(self.store.photos_dir, os.path.join(state, "trips_photos"))
        self.assertEqual(self.store.files_dir, os.path.join(state, "trips_files"))
        # Places and Trips share the file, each with its own tables, and opening Trips adds no rows.
        pstore = places.PlacesStore(self.db_path)
        self.addCleanup(pstore.close)
        conn = sqlite3.connect(self.db_path)
        self.addCleanup(conn.close)
        tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        self.assertTrue({"places", "trips", "trip_tickets", "trip_photos", "trip_comments"} <= tables)
        for t in ("trips", "trip_tickets", "trip_photos", "trip_comments"):
            self.assertEqual(conn.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0], 0, t)

    def test_reopening_is_idempotent(self):
        t = self.add()
        self.store.close()
        again = trips.TripsStore(self.db_path)
        self.addCleanup(again.close)
        self.assertEqual(again.get(t["id"])["title"], "Udaipur")

    def test_create_defaults(self):
        self.as_("amrita")
        t = self.add("  Coorg   weekend ")
        self.assertEqual(t["title"], "Coorg weekend")
        self.assertEqual((t["status"], t["status_label"]), ("planned", "Planned"))
        for key in ("destination", "start_date", "end_date", "stay_name", "stay_url", "stay_confirmation", "notes",
                    "rating_ayush", "rating_amrita", "rating_avg", "cover_url", "board_x"):
            self.assertIsNone(t[key], key)
        self.assertEqual((t["hidden_from_partner"], t["pinned"], t["tickets"], t["ticket_count"], t["tickets_total"]),
                         (False, False, [], 0, 0))
        self.assertEqual((t["added_by"], t["added_by_name"]), ("amrita", "Amrita"))

    def test_full_trip_round_trips(self):
        want = {"destination": "Rajasthan", "status": "upcoming", "start_date": "2026-12-20", "end_date": "2026-12-24",
                "stay_name": "Lake Pichola Haveli", "stay_url": "https://example.com/stay", "stay_confirmation": "HX-42",
                "notes": "Day 1: City Palace\nDay 2: boat ride", "pinned": True}
        t = self.add("Udaipur", **want)
        self.assertEqual({k: t[k] for k in want}, want)
        code, res = self.call("GET", f"/{t['id']}")
        self.assertEqual((code, res["trip"]["stay_confirmation"]), (200, "HX-42"))
        t = self.patch(t["id"], stay_url="booking.com/hotel/x", status="completed", destination="")
        self.assertEqual((t["stay_url"], t["status"], t["destination"]),
                         ("https://booking.com/hotel/x", "completed", None))

    def test_validation(self):
        for body, needle in (({}, "title"), ({"title": "x", "status": "maybe"}, "status"),
                             ({"title": "x", "start_date": "soon"}, "start_date"),
                             ({"title": "x", "start_date": "2026-05-04", "end_date": "2026-05-01"}, "end_date"),
                             ({"title": "x", "stay_url": "javascript:alert(1)"}, "stay_url"),
                             ({"title": "x" * 161}, "title"), ({"title": "x", "rating": 9}, "rating"),
                             ({"title": "x", "hidden_from_partner": "maybe"}, "hidden_from_partner")):
            code, res = self.call("POST", "", body)
            self.assertEqual(code, 400, body)
            self.assertIn(needle, res["error"])
        t = self.add(start_date="2026-05-04")
        code, res = self.call("PATCH", f"/{t['id']}", {"end_date": "2026-05-01"})
        self.assertEqual(code, 400, res)
        self.assertEqual(self.patch(t["id"], end_date="2026-05-04")["end_date"], "2026-05-04")

    def test_people_only_change_their_own_rating(self):
        t = self.add()
        self.as_("amrita")
        t = self.patch(t["id"], rating=4)
        self.assertEqual((t["rating_amrita"], t["rating_ayush"]), (4, None))
        self.assertEqual(self.call("PATCH", f"/{t['id']}", {"rating_ayush": 2})[0], 403)
        self.as_("ayush")
        t = self.patch(t["id"], rating=5)
        self.assertEqual(t["rating_avg"], 4.5)

    def test_moving_a_card_is_not_an_edit(self):
        t = self.add()
        self.now[0] += 60
        moved = self.patch(t["id"], board_x=10, board_y=-20)
        self.assertEqual((moved["board_x"], moved["board_y"], moved["updated_at"]), (10, -20, t["updated_at"]))

    def test_comments(self):
        t = self.add()
        self.as_("amrita")
        code, res = self.call("POST", f"/{t['id']}/comments", {"body": "can't wait"})
        self.assertEqual((code, len(res["trip"]["comments"])), (201, 1))
        cid = res["comment"]["id"]
        self.as_("ayush")
        code, res = self.call("DELETE", f"/{t['id']}/comments/{cid}")
        self.assertEqual((code, res["trip"]["comments"]), (200, []))

    def test_list_filters_sorts_and_counts(self):
        a = self.add("Goa", status="completed", start_date="2026-01-10")
        self.now[0] += 1
        self.as_("amrita")
        b = self.add("Munnar", status="upcoming", start_date="2026-08-01", notes="tea gardens")
        self.now[0] += 1
        self.add("Ladakh")
        self.ticket(a["id"], "Indigo 6E 123", type="flight", price=4500)
        code, res = self.call("GET", "")
        self.assertEqual([t["title"] for t in res["trips"]], ["Ladakh", "Munnar", "Goa"])
        self.assertEqual(res["meta"]["counts"]["tickets"], 1)
        self.assertEqual({s["id"]: s["count"] for s in res["meta"]["statuses"]},
                         {"planned": 1, "upcoming": 1, "completed": 1})
        self.assertEqual([t["title"] for t in self.call("GET", "", sort="start")[1]["trips"]], ["Goa", "Munnar", "Ladakh"])
        self.assertEqual([t["title"] for t in self.call("GET", "", status="upcoming")[1]["trips"]], ["Munnar"])
        self.assertEqual([t["title"] for t in self.call("GET", "", added_by="ayush")[1]["trips"]], ["Goa"])
        self.assertEqual([t["title"] for t in self.call("GET", "", q="TEA")[1]["trips"]], ["Munnar"])
        self.assertEqual([t["title"] for t in self.call("GET", "", q="6e 123")[1]["trips"]], ["Goa"])
        self.patch(b["id"], pinned=True)
        self.assertEqual(self.call("GET", "")[1]["trips"][0]["title"], "Munnar")
        self.assertEqual(self.call("GET", "", status="nope")[0], 400)

    def test_delete_trip(self):
        t = self.add()
        code, res = self.call("DELETE", f"/{t['id']}")
        self.assertEqual((code, res["deleted"]), (200, t["id"]))
        self.assertEqual(self.call("GET", f"/{t['id']}")[0], 404)
        self.assertEqual(self.call("DELETE", f"/{t['id']}")[0], 404)

    def test_method_and_path_errors(self):
        t = self.add()
        self.assertEqual(self.call("PUT", "")[0], 405)
        self.assertEqual(self.call("PUT", f"/{t['id']}")[0], 405)
        self.assertEqual(self.call("GET", "/0")[0], 404)
        self.assertEqual(self.call("GET", f"/{t['id']}/nope")[0], 404)
        self.assertEqual(self.call("POST", f"/{t['id']}/photos")[0], 415)
        self.assertEqual(self.call("POST", f"/{t['id']}/tickets/1/file")[0], 415)  # attachments are multipart
        self.assertIsNone(self.svc.route("GET", "/api/tripsx", None, {}))
        self.assertIsNone(self.svc.route("GET", "/api/places", None, {}))


class TicketTests(_Base):
    def test_ticket_crud(self):
        t = self.add()
        self.as_("amrita")
        k = self.ticket(t["id"])
        self.assertEqual((k["type"], k["type_label"], k["confirmation"], k["starts_at"], k["price"], k["file"]),
                         ("other", "Other", None, None, None, None))
        self.assertEqual(k["added_by"], "amrita")
        code, res = self.call("POST", f"/{t['id']}/tickets", {
            "title": "12965 Udaipur Express", "type": "train", "confirmation": "PNR 4521", "starts_at": "2026-12-20 06:15:00",
            "price": "₹1,250.50", "notes": "Coach B2, seats 41-42"})
        self.assertEqual(code, 201, res)
        train = res["ticket"]
        self.assertEqual((train["starts_at"], train["price"], train["confirmation"]),
                         ("2026-12-20T06:15", 1250.5, "PNR 4521"))
        # Dated tickets come first, by time; undated ones last.
        self.assertEqual([x["id"] for x in res["trip"]["tickets"]], [train["id"], k["id"]])
        self.assertEqual((res["trip"]["ticket_count"], res["trip"]["tickets_total"]), (2, 1250.5))
        code, res = self.call("PATCH", f"/{t['id']}/tickets/{k['id']}",
                              {"type": "stay", "title": "Haveli", "starts_at": "2026-12-19", "price": None})
        self.assertEqual((code, res["ticket"]["type"], res["ticket"]["starts_at"]), (200, "stay", "2026-12-19"))
        self.assertEqual([x["id"] for x in res["trip"]["tickets"]], [k["id"], train["id"]])
        code, res = self.call("GET", f"/{t['id']}/tickets")
        self.assertEqual((code, len(res["tickets"])), (200, 2))
        self.assertEqual(self.call("GET", f"/{t['id']}/tickets/{k['id']}")[1]["ticket"]["title"], "Haveli")
        code, res = self.call("DELETE", f"/{t['id']}/tickets/{k['id']}")
        self.assertEqual((code, [x["id"] for x in res["trip"]["tickets"]]), (200, [train["id"]]))
        self.assertEqual(self.call("DELETE", f"/{t['id']}/tickets/{k['id']}")[0], 404)

    def test_ticket_validation(self):
        t = self.add()
        for body, needle in (({}, "title"), ({"title": "x", "type": "boat"}, "type"),
                             ({"title": "x", "starts_at": "tomorrow"}, "starts_at"),
                             ({"title": "x", "starts_at": "2026-12-20T25:00"}, "starts_at"),
                             ({"title": "x", "price": -5}, "price"), ({"title": "x", "price": "lots"}, "price"),
                             ({"title": "x", "price": True}, "price")):
            code, res = self.call("POST", f"/{t['id']}/tickets", body)
            self.assertEqual(code, 400, body)
            self.assertIn(needle, res["error"])
        self.assertEqual(self.call("POST", "/999/tickets", {"title": "x"})[0], 404)
        other = self.add("Other")
        k = self.ticket(t["id"])
        # A ticket only answers under its own trip.
        self.assertEqual(self.call("PATCH", f"/{other['id']}/tickets/{k['id']}", {"title": "y"})[0], 404)
        self.assertEqual(self.call("DELETE", f"/{other['id']}/tickets/{k['id']}")[0], 404)

    def test_ticket_limit(self):
        t = self.add()
        with mock.patch.object(trips, "MAX_TICKETS_PER_TRIP", 2):
            self.ticket(t["id"])
            self.ticket(t["id"])
            self.assertEqual(self.call("POST", f"/{t['id']}/tickets", {"title": "3"})[0], 409)

    def test_attachment_lifecycle(self):
        t = self.add()
        k = self.ticket(t["id"])
        code, res = self.svc.upload_ticket_file(t["id"], k["id"], parts("../../etc/E-ticket\x01.PDF", PDF, "text/plain"))
        self.assertEqual(code, 201, res)
        f = res["ticket"]["file"]
        self.assertEqual((f["name"], f["mime"], f["size"]), ("E-ticket.pdf", "application/pdf", len(PDF)))
        self.assertTrue(f["url"].startswith(f"/pc/api/trips/{t['id']}/tickets/{k['id']}/file?v="))
        [stored] = self.files()
        self.assertTrue(stored.endswith(".pdf") and stored.startswith(f"{t['id']}-"))
        self.assertEqual(stat.S_IMODE(os.stat(os.path.join(self.store.files_dir, stored)).st_mode), 0o600)
        self.assertEqual(stat.S_IMODE(os.stat(self.store.files_dir).st_mode), 0o700)
        code, (data, mime, name, etag) = self.svc.ticket_file(t["id"], k["id"])
        self.assertEqual((code, data, mime, name), (200, PDF, "application/pdf", "E-ticket.pdf"))
        self.assertTrue(etag.startswith('"'))
        # Replacing swaps the file and removes the old one.
        code, res = self.svc.upload_ticket_file(t["id"], k["id"], parts("qr.png", PNG))
        self.assertEqual((code, res["ticket"]["file"]["mime"], res["ticket"]["file"]["name"]), (201, "image/png", "qr.png"))
        [png] = self.files()
        self.assertNotEqual(png, stored)
        self.assertTrue(png.endswith(".png"))
        code, res = self.call("DELETE", f"/{t['id']}/tickets/{k['id']}/file")
        self.assertEqual((code, res["ticket"]["file"]), (200, None))
        self.assertEqual(self.files(), [])
        self.assertEqual(self.call("DELETE", f"/{t['id']}/tickets/{k['id']}/file")[0], 404)
        self.assertEqual(self.svc.ticket_file(t["id"], k["id"])[0], 404)

    def test_attachment_rejects(self):
        t = self.add()
        k = self.ticket(t["id"])
        for p, status in ((parts("x.pdf", b"<html><script>"), 415), (parts("x.pdf", b""), 400), ([], 400),
                          (parts("a.pdf", PDF) + parts("b.pdf", PDF), 400)):
            code, res = self.svc.upload_ticket_file(t["id"], k["id"], p)
            self.assertEqual(code, status, res)
        with mock.patch.object(trips, "MAX_FILE_BYTES", 10):
            self.assertEqual(self.svc.upload_ticket_file(t["id"], k["id"], parts("x.pdf", PDF))[0], 413)
        self.assertEqual(self.svc.upload_ticket_file(t["id"], 999, parts("x.pdf", PDF))[0], 404)
        self.assertEqual(self.svc.upload_ticket_file(999, k["id"], parts("x.pdf", PDF))[0], 404)
        self.assertEqual(self.files(), [])

    def test_deleting_removes_files(self):
        t = self.add()
        a, b = self.ticket(t["id"], "a"), self.ticket(t["id"], "b")
        for k in (a, b):
            self.assertEqual(self.svc.upload_ticket_file(t["id"], k["id"], parts("x.pdf", PDF))[0], 201)
        self.assertEqual(len(self.files()), 2)
        self.call("DELETE", f"/{t['id']}/tickets/{a['id']}")
        self.assertEqual(len(self.files()), 1)
        self.call("DELETE", f"/{t['id']}")
        self.assertEqual(self.files(), [])

    def test_file_paths_stay_inside_the_files_dir(self):
        for bad in ("../places.db", "/etc/passwd", "1-0123456789abcdef.exe", "1-0123456789abcdef.pdf/../x", None, ""):
            self.assertIsNone(self.svc._file_path(bad), bad)
        self.assertTrue(self.svc._file_path("1-0123456789abcdef.pdf").startswith(os.path.realpath(self.store.files_dir)))
        self.assertEqual(trips.sniff_file(PDF), "pdf")
        self.assertIsNone(trips.sniff_file(b"GIF89a"))

    def test_content_disposition(self):
        self.assertEqual(trips.content_disposition("Train ticket.pdf"),
                         "inline; filename=\"Train ticket.pdf\"; filename*=UTF-8''Train%20ticket.pdf")
        self.assertIn("filename*=UTF-8''%E0%A4%89", trips.content_disposition("उदयपुर.pdf"))


class SurpriseTests(_Base):
    """`hidden_from_partner`: Ayush stages a surprise; Amrita's API can't see or touch it until he flips it."""

    def setUp(self):
        super().setUp()
        self.visible = self.add("Coorg")
        self.secret = self.add("Udaipur", hidden_from_partner=True, status="upcoming")
        self.k = self.ticket(self.secret["id"], "Flight", type="flight", confirmation="ABC123")
        self.assertEqual(self.svc.upload_ticket_file(self.secret["id"], self.k["id"], parts("e.pdf", PDF))[0], 201)
        self.svc.add_comment(self.secret["id"], {"body": "she'll love it"})

    def test_admin_sees_everything(self):
        self.assertTrue(self.secret["hidden_from_partner"])
        code, res = self.call("GET", "")
        self.assertEqual([t["title"] for t in res["trips"]], ["Udaipur", "Coorg"])
        self.assertEqual((res["meta"]["counts"]["hidden"], res["meta"]["counts"]["total"]), (1, 2))
        self.assertEqual(self.call("GET", f"/{self.secret['id']}")[0], 200)
        self.assertEqual(self.svc.ticket_file(self.secret["id"], self.k["id"])[0], 200)

    def test_partner_never_sees_a_hidden_trip(self):
        self.as_("amrita")
        sid, kid = self.secret["id"], self.k["id"]
        code, res = self.call("GET", "")
        self.assertEqual([t["title"] for t in res["trips"]], ["Coorg"])
        self.assertEqual((res["meta"]["counts"]["total"], res["meta"]["counts"]["hidden"],
                          res["meta"]["counts"]["tickets"], res["meta"]["counts"]["upcoming"]), (1, 0, 0, 0))
        self.assertEqual(self.call("GET", "", q="udaipur")[1]["trips"], [])
        self.assertEqual(self.call("GET", "", q="ABC123")[1]["trips"], [])
        for method, path, body in (("GET", f"/{sid}", None), ("PATCH", f"/{sid}", {"title": "x"}),
                                   ("DELETE", f"/{sid}", None), ("POST", f"/{sid}/comments", {"body": "?"}),
                                   ("DELETE", f"/{sid}/comments/1", None), ("GET", f"/{sid}/photos", None),
                                   ("GET", f"/{sid}/tickets", None), ("POST", f"/{sid}/tickets", {"title": "x"}),
                                   ("GET", f"/{sid}/tickets/{kid}", None),
                                   ("PATCH", f"/{sid}/tickets/{kid}", {"title": "x"}),
                                   ("DELETE", f"/{sid}/tickets/{kid}", None),
                                   ("DELETE", f"/{sid}/tickets/{kid}/file", None),
                                   ("PATCH", f"/{sid}/photos/1", {"caption": "x"}), ("DELETE", f"/{sid}/photos/1", None)):
            code, res = self.call(method, path, body)
            # Same answer as a trip that doesn't exist, so a surprise can't be probed for.
            self.assertEqual((code, res), (404, {"error": "trip not found"}), (method, path))
        self.assertEqual(self.svc.ticket_file(sid, kid), (404, {"error": "trip not found"}))
        self.assertEqual(self.svc.photo_file(sid, 1)[0], 404)
        self.assertEqual(self.svc.upload_ticket_file(sid, kid, parts("x.pdf", PDF))[0], 404)
        with self.assertRaises(places.PlacesError) as e:
            self.svc.upload_photos(sid, parts("x.jpg", tp.JPEG))
        self.assertEqual(e.exception.status, 404)
        # Nothing was changed or removed behind the 404s.
        self.as_("ayush")
        t = self.call("GET", f"/{sid}")[1]["trip"]
        self.assertEqual((t["title"], len(t["tickets"]), len(t["comments"]), t["tickets"][0]["file"] is not None),
                         ("Udaipur", 1, 1, True))

    def test_only_an_admin_can_hide(self):
        self.as_("amrita")
        code, res = self.call("POST", "", {"title": "Sneaky", "hidden_from_partner": True})
        self.assertEqual(code, 403, res)
        code, res = self.call("PATCH", f"/{self.visible['id']}", {"hidden_from_partner": True})
        self.assertEqual(code, 403, res)
        # Sending back the false she was shown is harmless.
        t = self.add("Open", hidden_from_partner=False)
        self.assertFalse(t["hidden_from_partner"])
        self.assertFalse(self.patch(self.visible["id"], hidden_from_partner=False, notes="hi")["hidden_from_partner"])

    def test_flipping_reveals_the_trip_and_its_tickets(self):
        self.patch(self.secret["id"], hidden_from_partner=False)
        self.as_("amrita")
        code, res = self.call("GET", f"/{self.secret['id']}")
        self.assertEqual(code, 200, res)
        self.assertEqual(res["trip"]["tickets"][0]["confirmation"], "ABC123")
        self.assertEqual(self.svc.ticket_file(self.secret["id"], self.k["id"])[0], 200)
        self.assertEqual([t["title"] for t in self.call("GET", "")[1]["trips"]], ["Udaipur", "Coorg"])
        # And back again.
        self.as_("ayush")
        self.patch(self.secret["id"], hidden_from_partner=True)
        self.as_("amrita")
        self.assertEqual(self.call("GET", f"/{self.secret['id']}")[0], 404)

    def test_hiding_a_partners_trip(self):
        self.as_("amrita")
        mine = self.add("Her plan")
        self.as_("ayush")
        self.patch(mine["id"], hidden_from_partner=True)
        self.as_("amrita")
        self.assertEqual(self.call("GET", f"/{mine['id']}")[0], 404)


@unittest.skipIf(tp.PILImage is None, "Pillow not installed")
class PhotoTests(_Base):
    def test_photo_lifecycle(self):
        t = self.add()
        code, res = self.svc.upload_photos(t["id"], parts("a.jpg", tp.make_image(), caption="lake"))
        self.assertEqual(code, 201, res)
        trip = res["trip"]
        self.assertEqual((trip["photo_count"], trip["cover_photo_id"]), (1, res["photos"][0]["id"]))
        self.assertTrue(trip["cover_thumb_url"].startswith(f"/pc/api/trips/{t['id']}/photos/"))
        phid = res["photos"][0]["id"]
        code, (data, ctype, _) = self.svc.photo_file(t["id"], phid, thumb=True)
        self.assertEqual((code, data[:4], ctype), (200, b"RIFF", "image/webp"))
        self.assertEqual(len(os.listdir(self.store.photos_dir)), 2)
        code, res = self.call("PATCH", f"/{t['id']}/photos/{phid}", {"caption": "Pichola"})
        self.assertEqual((code, res["photo"]["caption"]), (200, "Pichola"))
        self.call("DELETE", f"/{t['id']}")
        self.assertEqual(os.listdir(self.store.photos_dir), [])


class ParseTicketTests(_Base):
    def fields(self, text):
        res = ticket_parse.parse_text(text)
        return res["fields"], res["matched"]

    def test_irctc_ers(self):
        f, matched = self.fields(IRCTC_ERS)
        self.assertTrue(matched)
        self.assertEqual(f, {
            "type": "train", "title": "20646 Mao Vandebharat · YPR → UD", "confirmation": "4417730192",
            "starts_at": "2027-02-25", "price": 3056.3,
            "notes": "Class: AC Chair Car (CC)\nSeats: C3/1 WS, C3/2 NC (CNF)",
        })

    def test_irctc_without_layout_keeps_one_seat_each(self):
        flat = "\n\n".join(cell.strip() for line in IRCTC_ERS.splitlines() for cell in line.split("   ") if cell.strip())
        f, matched = self.fields(flat)
        self.assertTrue(matched)
        self.assertEqual((f["confirmation"], f["starts_at"], f["price"]), ("4417730192", "2027-02-25", 3056.3))
        self.assertIn("Seats: C3/1 WS, C3/2 NC (CNF)", f["notes"])

    def test_amazon_pay_train(self):
        f, matched = self.fields(AMAZON_TRAIN)
        self.assertTrue(matched)
        self.assertEqual(f["type"], "train")
        self.assertEqual(f["title"], "12965 Udaipur City Exp · BDTS → UDZ")
        self.assertEqual(f["confirmation"], "4521987630")
        self.assertEqual(f["starts_at"], "2026-12-20T18:15")
        self.assertEqual(f["price"], 1263.6)
        self.assertEqual(f["notes"], "Class: Sleeper (SL)\nSeats: S5/32 LB, S5/35 LB (CNF)\nArrives 21 Dec 2026 · 09:40")

    def test_airbnb_stay(self):
        f, matched = self.fields(AIRBNB)
        self.assertTrue(matched)
        self.assertEqual(f, {
            "type": "stay", "title": "Seaside Cottage near Malpe Beach", "confirmation": "HMXK4P2ZQ9",
            "starts_at": "2027-02-25T15:00", "price": 26820.5,
            "notes": "Check-out 28 Feb 2027 · 3 nights · 2 guests · via Airbnb",
        })

    def test_indigo_flight(self):
        f, matched = self.fields(INDIGO)
        self.assertTrue(matched)
        self.assertEqual(f, {
            "type": "flight", "title": "IndiGo 6E 2134 · BLR → DEL", "confirmation": "K7XM2P",
            "starts_at": "2026-12-20T06:15", "price": 5312.0, "notes": "Seat 14C · Baggage 15kg",
        })

    def test_redbus(self):
        f, matched = self.fields(REDBUS)
        self.assertTrue(matched)
        self.assertEqual(f["type"], "bus")
        self.assertEqual(f["title"], "VRL Travels · Bengaluru → Mangaluru")
        self.assertEqual((f["confirmation"], f["starts_at"], f["price"]), ("TT9X42715831", "2027-02-24T22:30", 1800.0))
        self.assertEqual(f["notes"], "Seats: 12, 13\nBoarding: Anand Rao Circle")

    def test_unknown_and_empty_text(self):
        self.assertEqual(ticket_parse.parse_text(""), {"fields": {}, "matched": False})
        self.assertEqual(ticket_parse.parse_text("   \n "), {"fields": {}, "matched": False})
        f, matched = self.fields("Receipt\nInvoice date 01 Jan 2027\nEvent on 14 Feb 2027\nTotal: Rs. 499")
        self.assertFalse(matched)
        self.assertEqual(f, {"starts_at": "2027-02-14", "price": 499.0})
        f, matched = self.fields("Dear customer, thank you.")
        self.assertEqual((f, matched), ({}, False))

    def test_fields_are_valid_ticket_input(self):
        tid = self.add()["id"]
        for text in (IRCTC_ERS, AMAZON_TRAIN, AIRBNB, INDIGO, REDBUS):
            f, _ = self.fields(text)
            code, res = self.call("POST", f"/{tid}/tickets", f)
            self.assertEqual(code, 201, (res, f))

    def test_service_reads_one_file(self):
        seen = []

        def extract(data, kind):
            seen.append(kind)
            return INDIGO

        code, res = self.svc.parse_ticket(parts("e-ticket.pdf", PDF), extract)
        self.assertEqual((code, res["matched"], res["fields"]["confirmation"]), (200, True, "K7XM2P"))
        self.assertEqual(self.svc.parse_ticket(parts("shot.png", PNG), extract)[0], 200)
        self.assertEqual(seen, ["pdf", "png"])
        self.assertEqual(self.svc.parse_ticket([], extract)[0], 400)
        self.assertEqual(self.svc.parse_ticket(parts("a.pdf", PDF) + parts("b.pdf", PDF), extract)[0], 400)
        self.assertEqual(self.svc.parse_ticket(parts("a.txt", b"hello there"), extract)[0], 415)
        self.assertEqual(self.svc.parse_ticket(parts("a.gif", b"GIF89a" + b"\0" * 20), extract)[0], 415)
        with mock.patch.object(trips, "MAX_FILE_BYTES", 10):
            self.assertEqual(self.svc.parse_ticket(parts("a.pdf", PDF), extract)[0], 413)
        self.assertEqual(len(seen), 2)
        self.assertEqual(self.files(), [])  # nothing is stored

    def test_unreadable_files_answer_empty(self):
        with mock.patch.object(ticket_parse.shutil, "which", return_value=None):
            self.assertEqual(ticket_parse.extract_text(PDF, "pdf"), "")
            self.assertEqual(ticket_parse.extract_text(PNG, "png"), "")
            self.assertEqual(self.svc.parse_ticket(parts("x.png", PNG)), (200, {"fields": {}, "matched": False}))
        broken = mock.Mock(side_effect=RuntimeError("boom"))
        with mock.patch.object(ticket_parse, "PDF_READERS", (broken,)):
            self.assertEqual(ticket_parse.extract_text(PDF, "pdf"), "")
        self.assertEqual(self.call("POST", "/parse-ticket", {})[0], 415)
        self.assertEqual(self.call("GET", "/parse-ticket")[0], 405)

    @unittest.skipUnless(shutil.which("pdftotext"), "pdftotext not installed")
    def test_real_pdf_through_pdftotext(self):
        pdf = text_pdf(["IndiGo Boarding Pass", "PNR: Q4ZT8M", "Flight 6E 6151  BLR -> GOI",
                        "Departure: 05 Mar 2027 07:40", "Total Amount: Rs. 3,456.00"])
        text = ticket_parse.extract_text(pdf, "pdf")
        self.assertIn("Q4ZT8M", text)
        code, res = self.svc.parse_ticket(parts("bp.pdf", pdf))
        self.assertEqual(code, 200)
        self.assertEqual(res["fields"], {"type": "flight", "title": "IndiGo 6E 6151 · BLR → GOI",
                                         "confirmation": "Q4ZT8M", "starts_at": "2027-03-05T07:40",
                                         "price": 3456.0})


class HttpTripsTests(tp.HttpPlacesTests):
    """Runs on the Places HTTP harness: real server, real sessions for both people."""

    def setUp(self):
        super().setUp()
        self.trips_store = trips.TripsStore(os.path.join(self.tmp.name, "places.db"))
        svc = trips.TripsService(store=self.trips_store)
        self.addCleanup(self.trips_store.close)
        p = mock.patch.object(pcapi, "TRIPS", svc)
        p.start()
        self.addCleanup(p.stop)

    def upload(self, path, name, data, headers):
        body, ctype = tp.multipart([(name, data, "application/octet-stream")])
        r = urllib.request.Request(self.base + path, data=body, headers={**headers, "Content-Type": ctype},
                                   method="POST")
        try:
            with urllib.request.urlopen(r, timeout=8) as resp:
                import json
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as e:
            e.read()
            e.close()
            return e.code, None

    def test_both_of_us_over_http(self):
        code, res, _ = self.req("POST", "/pc/api/trips", {"title": "Munnar", "start_date": "2026-08-01"}, self.amrita)
        self.assertEqual((code, res["trip"]["added_by"]), (201, "amrita"))
        path = f"/pc/api/trips/{res['trip']['id']}"
        code, res, _ = self.req("POST", path + "/tickets", {"title": "KSRTC", "type": "bus", "price": 800}, self.ayush)
        self.assertEqual((code, res["ticket"]["type"]), (201, "bus"))
        kpath = f"{path}/tickets/{res['ticket']['id']}"
        code, res = self.upload(kpath + "/file", "ksrtc.pdf", PDF, self.amrita)
        self.assertEqual((code, res["ticket"]["file"]["name"]), (201, "ksrtc.pdf"))
        code, data, hdrs = self.req("GET", kpath + "/file", headers=self.ayush)
        self.assertEqual((code, data, hdrs["Content-Type"]), (200, PDF, "application/pdf"))
        self.assertTrue(hdrs["Content-Disposition"].startswith('inline; filename="ksrtc.pdf"'))
        self.assertTrue(hdrs["Cache-Control"].startswith("private"))
        self.assertEqual(hdrs["X-Content-Type-Options"], "nosniff")
        self.assertIn("sandbox", hdrs["Content-Security-Policy"])
        self.assertIn(self.req("GET", kpath + "/file")[0], (401, 403))
        self.assertEqual(self.req("PATCH", kpath, {"confirmation": "PNR9"}, self.amrita)[0], 200)
        self.assertEqual(self.req("PATCH", path, {"rating_ayush": 1}, self.amrita)[0], 403)
        self.assertEqual(self.req("DELETE", kpath + "/file", headers=self.amrita)[0], 200)
        self.assertEqual(self.req("DELETE", kpath, headers=self.amrita)[0], 200)
        self.assertEqual(self.req("DELETE", path, headers=self.amrita)[0], 200)

    def test_surprise_over_http(self):
        code, res, _ = self.req("POST", "/pc/api/trips", {"title": "Udaipur", "hidden_from_partner": True}, self.ayush)
        self.assertEqual((code, res["trip"]["hidden_from_partner"]), (201, True))
        path = f"/pc/api/trips/{res['trip']['id']}"
        _, res, _ = self.req("POST", path + "/tickets", {"title": "Flight", "type": "flight"}, self.ayush)
        kpath = f"{path}/tickets/{res['ticket']['id']}"
        self.assertEqual(self.upload(kpath + "/file", "e.pdf", PDF, self.ayush)[0], 201)
        code, res, _ = self.req("GET", "/pc/api/trips", headers=self.amrita)
        self.assertEqual((code, res["trips"]), (200, []))
        for p in (path, path + "/tickets", kpath, kpath + "/file", path + "/photos/1"):
            self.assertEqual(self.req("GET", p, headers=self.amrita)[0], 404, p)
        self.assertEqual(self.upload(kpath + "/file", "x.pdf", PDF, self.amrita)[0], 404)
        self.assertEqual(self.req("POST", "/pc/api/trips", {"title": "x", "hidden_from_partner": True}, self.amrita)[0], 403)
        self.assertEqual(self.req("PATCH", path, {"hidden_from_partner": False}, self.ayush)[0], 200)
        code, res, _ = self.req("GET", "/pc/api/trips", headers=self.amrita)
        self.assertEqual([t["title"] for t in res["trips"]], ["Udaipur"])
        self.assertEqual(self.req("GET", kpath + "/file", headers=self.amrita)[0], 200)

    @unittest.skipIf(tp.PILImage is None, "Pillow not installed")
    def test_photo_upload_and_download(self):
        _, res, _ = self.req("POST", "/pc/api/trips", {"title": "Goa"}, self.amrita)
        path = f"/pc/api/trips/{res['trip']['id']}/photos"
        body, ctype = tp.multipart([("a.jpg", tp.make_image(), "image/jpeg")])
        r = urllib.request.Request(self.base + path, data=body, headers={**self.amrita, "Content-Type": ctype}, method="POST")
        with urllib.request.urlopen(r, timeout=8) as resp:
            self.assertEqual(resp.status, 201)
        code, data, hdrs = self.req("GET", path + "/1?thumb=1", headers=self.ayush)
        self.assertEqual((code, data[:4], hdrs["Content-Type"]), (200, b"RIFF", "image/webp"))


    def test_parse_ticket_over_http(self):
        with mock.patch.object(ticket_parse, "extract_text", return_value=AIRBNB):
            code, res = self.upload("/pc/api/trips/parse-ticket", "airbnb.pdf", PDF, self.amrita)
            self.assertEqual((code, res["matched"], res["fields"]["confirmation"]), (200, True, "HMXK4P2ZQ9"))
            r = urllib.request.Request(self.base + "/pc/api/trips/parse-ticket", data=PNG, method="POST",
                                       headers={**self.ayush, "Content-Type": "image/png", "X-Filename": "s.png"})
            with urllib.request.urlopen(r, timeout=8) as resp:
                import json
                self.assertEqual(json.loads(resp.read())["fields"]["type"], "stay")
        self.assertEqual(self.upload("/pc/api/trips/parse-ticket", "x.txt", b"plain text", self.ayush)[0], 415)
        self.assertIn(self.upload("/pc/api/trips/parse-ticket", "x.pdf", PDF, {})[0], (401, 403))

    def test_trips_need_a_session(self):
        for method, path in (("GET", ""), ("POST", ""), ("PATCH", "/1"), ("DELETE", "/1"), ("POST", "/1/comments"),
                             ("POST", "/1/photos"), ("POST", "/1/tickets"), ("POST", "/1/tickets/1/file"),
                             ("GET", "/1/tickets/1/file"), ("POST", "/parse-ticket")):
            code, _, _ = self.req(method, "/pc/api/trips" + path, {} if method in ("POST", "PATCH") else None)
            self.assertIn(code, (401, 403), (method, path))
        self.assertEqual(self.trips_store.list_all(), [])

    def test_member_allowlist(self):
        allowed = auth_users.is_member_allowed_request
        for m in ("GET", "POST", "PATCH", "DELETE"):
            self.assertTrue(allowed(m, "/api/trips/3/tickets/1/file"), m)
        self.assertFalse(allowed("PUT", "/api/trips/3"))
        self.assertFalse(allowed("GET", "/api/tripsx"))


# Inherited Places tests already run in test_places.py.
for _name in dir(tp.HttpPlacesTests):
    if _name.startswith("test_") and _name not in vars(HttpTripsTests):
        setattr(HttpTripsTests, _name, None)
del _name


if __name__ == "__main__":
    unittest.main()
