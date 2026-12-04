"""The parser, tested offline on a payload shaped like Instagram's Reels feed response.

The sample below is hand-made, not captured from Instagram. These tests prove the parser and the CSV writer,
not that Instagram still sends this shape.

Run:  python3 -m unittest discover -s part1/instagram_reels_scraper/tests -t part1/instagram_reels_scraper/tests
"""
import csv
import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "src")))
import reels_scraper as rs  # noqa: E402

SAMPLE = {
    "data": {"xdt_api__v1__clips__home__connection_v2": {"edges": [
        {"node": {"media": {
            "code": "ABC123xyz", "taken_at": 1764800000, "media_type": 2, "product_type": "clips",
            "user": {"username": "chef_ravi", "full_name": "Ravi", "is_verified": True},
            "caption": {"text": "Paneer tikka 10 min mein #recipe #paneer @foodie.hub"},
            "like_count": 15234, "comment_count": 312, "play_count": 480000, "video_duration": 27.43,
            "clips_metadata": {"music_info": {"music_asset_info": {
                "title": "Kesariya", "display_artist": "Arijit Singh"}}},
        }}},
        {"node": {"media": {
            "code": "DEF456", "taken_at": 1764700000, "media_type": 2, "product_type": "clips",
            "owner": {"username": "travel_neha"},
            "caption": None, "like_count": 900, "comment_count": 12, "ig_play_count": 20000,
            "clips_metadata": {"original_sound_info": {"original_audio_title": "Original audio"}},
        }}},
        {"node": {"media": {  # a photo post: must be ignored
            "code": "PHOTO1", "taken_at": 1, "media_type": 1, "product_type": "feed",
            "user": {"username": "x"}}}},
    ]}}
}


class ParserTest(unittest.TestCase):
    def setUp(self):
        self.cache = {}
        self.found = rs.harvest(SAMPLE, self.cache)

    def test_finds_reels_and_skips_photos(self):
        self.assertEqual(self.found, 2)
        self.assertEqual(set(self.cache), {"ABC123xyz", "DEF456"})

    def test_reel_with_music(self):
        a = self.cache["ABC123xyz"]
        self.assertEqual(a["username"], "chef_ravi")
        self.assertEqual(a["likes"], 15234)
        self.assertEqual(a["comments"], 312)
        self.assertEqual(a["plays"], 480000)
        self.assertEqual(a["hashtags"], "#recipe #paneer")
        self.assertEqual(a["mentions"], "@foodie.hub")
        self.assertEqual(a["audio"], "Kesariya - Arijit Singh")
        self.assertIs(a["audio_is_original"], False)
        self.assertEqual(a["duration_sec"], 27.4)
        self.assertTrue(a["posted_at"].startswith("2025-12-03"))
        self.assertEqual(a["url"], "https://www.instagram.com/reel/ABC123xyz/")

    def test_reel_with_owner_and_original_audio(self):
        b = self.cache["DEF456"]
        self.assertEqual(b["username"], "travel_neha")
        self.assertEqual(b["plays"], 20000)
        self.assertEqual(b["caption"], "")
        self.assertIs(b["audio_is_original"], True)

    def test_later_payload_without_counts_keeps_earlier_counts(self):
        thin = {"code": "ABC123xyz", "taken_at": 1764800000, "media_type": 2, "product_type": "clips",
                "user": {"username": "chef_ravi"}}
        rs.harvest({"x": [thin]}, self.cache)
        self.assertEqual(self.cache["ABC123xyz"]["likes"], 15234)

    def test_json_prefix_and_url(self):
        self.assertEqual(rs.load_json_text('for (;;);{"a":1}'), {"a": 1})
        self.assertIsNone(rs.load_json_text("<html>"))
        m = rs.REEL_URL_RE.search("https://www.instagram.com/reels/ABC123xyz/")
        self.assertEqual(m.group(1), "ABC123xyz")

    def test_csv_round_trip_and_dedupe(self):
        with tempfile.TemporaryDirectory() as d:
            out = Path(d) / "r.csv"
            rs.write_row(out, {**self.cache["ABC123xyz"], "seen_order": 1, "data_found": True})
            rs.write_row(out, {**self.cache["DEF456"], "seen_order": 2, "data_found": True})
            codes, n = rs.existing_shortcodes(out)
            self.assertEqual(codes, {"ABC123xyz", "DEF456"})
            self.assertEqual(n, 2)
            with out.open(encoding="utf-8-sig", newline="") as f:
                rows = list(csv.DictReader(f))
            self.assertTrue(rows[0]["caption"].startswith("Paneer"))
            self.assertEqual(rows[1]["username"], "travel_neha")

    def test_data_stays_outside_the_repository(self):
        repo = Path(__file__).resolve().parents[3]
        self.assertNotIn(str(repo), str(rs.DATA_DIR.resolve()))


if __name__ == "__main__":
    unittest.main()
