# Instagram Reels feed scraper

Aapke account par jo reels (doosre accounts ki) dikhti hain, ye script unhe ek-ek karke kuch second "dekhti" hai, aur har reel ka data CSV mein likhti hai. Reels usi order mein aati hain jisme Instagram ne aapko dikhayi.

Ye tool Layer A ka hissa nahi hai. Ye Test T0 ya kisi Receptor se baat nahi karta, aur ise sirf aap apne computer par haath se chalate ho.

## Files

| File | Kya hai |
| --- | --- |
| `src/reels_scraper.py` | scraper |
| `tests/test_reels_scraper.py` | parser ke offline tests. Kuch install nahi karna padta |
| `requirements.txt` | Playwright, jo sirf scraper chalane ke liye chahiye |

## Setup (sirf ek baar, apne computer par)

```
pip install -r part1/instagram_reels_scraper/requirements.txt
python -m playwright install chromium
```

## Chalana

```
python part1/instagram_reels_scraper/src/reels_scraper.py --count 30
```

1. Ek browser window khulegi. Pehli baar usme apne Instagram account se **khud** login karo. Password script ke paas kabhi nahi jaata.
2. Home feed dikhne lage to terminal mein Enter dabao.
3. Script Reels feed kholegi aur har reel 5 se 12 second dekh kar aage badhegi.

## Data aur login kahan save hota hai

Dono repository ke **bahar**, `~/instagram_reels/` mein save hote hain:

- `~/instagram_reels/ig_profile/` mein browser ka login session rehta hai. Isliye agli baar login nahi karna padta. Ye folder kisi ke saath share mat karna.
- `~/instagram_reels/reels_data.csv` (Excel mein khulti hai) aur `reels_data.jsonl` mein data rehta hai.

Ye repository public hai, aur `tools/build_artifact.py` working tree ki har file ship karta hai. Isliye `--out` ya `--profile-dir` ko repository ke andar ka path mat dena.

## Options

| Option | Kaam | Default |
| --- | --- | --- |
| `--count` | kitni reels | 30 |
| `--min-watch` / `--max-watch` | har reel kitne second dekhni hai | 5 / 12 |
| `--out` | CSV file | `~/instagram_reels/reels_data.csv` |
| `--profile-dir` | browser login folder | `~/instagram_reels/ig_profile` |
| `--headless` | browser window chhupa do (login ho chuka ho tab) | off |

Ek hi reel dobara aaye to skip ho jaati hai, chahe pichhle run mein aayi ho.

## Har reel ka data

`seen_order`, `seen_at`, `shortcode`, `url`, `username`, `full_name`, `is_verified`, `caption`, `hashtags`, `mentions`, `likes`, `comments`, `views`, `plays`, `duration_sec`, `audio`, `audio_is_original`, `posted_at`, `data_found`

Sabhi times UTC mein hain. Agar kisi creator ne likes chhupa rakhe hain to woh column khaali rahega. Agar `data_found` = False hai to us reel ka sirf link mila, baaki data nahi mila.

Data page ke HTML se nahi, balki us JSON se nikalta hai jo Instagram ka web app khud load karta hai. Isliye layout badalne par bhi ye kaam karta rehta hai.

## Tests

```
python3 -m unittest discover -s part1/instagram_reels_scraper/tests -t part1/instagram_reels_scraper/tests
```

Pipeline bhi yahi command chalati hai. Tests haath se banaye gaye sample data par chalte hain, Instagram ke asli response par nahi. Ye parser aur CSV ko prove karte hain, lekin ye prove nahi karte ki Instagram abhi bhi wahi format bhejta hai.

## Dhyaan rakhein

- Instagram ki terms automated data collection allow nahi karti. Bahut zyada ya bahut tez chalaoge to account temporary block ho sakta hai, ya verification maangi ja sakti hai. Ek run mein 30 se 50 reels rakho aur din mein kuch hi baar chalao.
- Agar Instagram checkpoint ya verification dikhaye, to use browser mein khud complete karo, phir script dobara chalao.
