#!/usr/bin/env python3
import argparse, json, pathlib

WSRV = "https://wsrv.nl"
GH_RAW = "https://raw.githubusercontent.com/himyjan/Kizzy-Enhanced/master"

def icon_url(svg: str) -> str:
    return f"{WSRV}/?url={GH_RAW}/{svg}&w=512&h=512&output=png"

PLATFORM_ICONS = {
    "nintendo": icon_url("nintendo.svg"),
    "nintendo-switch": icon_url("nintendo.svg"),
    "nintendo-switch-2": icon_url("nintendo-switch-2.svg"),
    "wii-u": icon_url("wii-u.svg"),
    "n3ds": icon_url("n3ds.svg"),
    "xbox": icon_url("xbox.svg"),
    "ps5": icon_url("ps5.svg"),
    "ps4": icon_url("ps4.svg"),
    "droideck": icon_url("droideck.svg"),
    "eden": icon_url("eden.svg"),
    "samsung": icon_url("samsung.svg"),
    "ios": icon_url("ios.svg"),
    "android": icon_url("android.svg"),
}

def main() -> None:
    parser = argparse.ArgumentParser(description="Maintain and audit platform icon URLs for games.json")
    parser.add_argument("--games", default="games.json", help="Path to games.json")
    parser.add_argument("--titles", nargs="*", default=[], help="Optional exact game titles to set link to their label platform icon")
    parser.add_argument("--apply", action="store_true", help="Write updates back to games.json")
    args = parser.parse_args()
    path = pathlib.Path(args.games)
    items = json.loads(path.read_text())
    target_titles = set(args.titles)
    updated = 0
    for item in items:
        label = str(item.get("label", "")).strip().lower()
        title = str(item.get("title", ""))
        if title in target_titles and label in PLATFORM_ICONS:
            new_link = PLATFORM_ICONS[label]
            if item.get("link") != new_link:
                item["link"] = new_link
                updated += 1
    wsrv_count = sum(1 for x in items if "wsrv.nl" in str(x.get("link", "")))
    empty_count = sum(1 for x in items if not x.get("link"))
    unknown_labels = sorted({str(x.get("label", "")).strip().lower() for x in items if str(x.get("label", "")).strip().lower() not in PLATFORM_ICONS})
    print(f"Total entries: {len(items)} | wsrv.nl: {wsrv_count} | empty link: {empty_count} | unknown labels: {unknown_labels}")
    if args.apply:
        path.write_text(json.dumps(items, indent=2, ensure_ascii=False) + nl)
        print(f"Updated {updated} entries in {path}")
    else:
        print(f"Dry run: {updated} entries would change (pass --apply to write)")

if __name__ == "__main__":
    main()
