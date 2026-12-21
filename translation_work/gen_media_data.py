#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Add the Manual RPC home-card 'Media data' label to every locale.

Idempotent: rewrites the value in place when the string already exists.
Translations are native-language equivalents of the English label (no English
fallback for any of the 87 locales). Brand/tech words are kept as-is where the
target language normally does so, but the label itself is never left in English.
"""
import os
import re

RES = "common/resources/src/main/res"
NAME = "home_manual_rpc_media_data"

TRANSLATIONS = {
    "": "Media data",
    "af": "Media-data",
    "am": "የሚዲያ ውሂብ",
    "ar": "بيانات الوسائط",
    "az": "Media məlumatları",
    "be": "Даныя медыя",
    "bg": "Медийни данни",
    "bn": "মিডিয়া ডেটা",
    "bo": "མེདི་ཡའི་དེ་ཏ་",
    "bs": "Podaci o medijima",
    "ca": "Dades de mitjans",
    "cs": "Data médií",
    "cy": "Data cyfryngau",
    "da": "Mediedata",
    "de": "Mediendaten",
    "el": "Δεδομένα πολυμέσων",
    "eo": "Amaskomunikilaj datumoj",
    "es": "Datos de medios",
    "et": "Meegiandmed",
    "eu": "Multimedia datuak",
    "fa": "داده‌های رسانه",
    "fi": "Mediatiedot",
    "fil": "Data ng media",
    "fr": "Données multimédias",
    "gl": "Datos de medios",
    "gu": "મીડિયા ડેટા",
    "he": "נתוני מדיה",
    "hi": "मीडिया डेटा",
    "hr": "Podaci o medijima",
    "hu": "Médiaadatok",
    "hy": "Մեդիա տվյալներ",
    "id": "Data media",
    "in": "Data media",
    "is": "Miðlugögn",
    "it": "Dati multimediali",
    "ja": "メディアデータ",
    "jv": "Data media",
    "ka": "მედიის მონაცემები",
    "kk": "Медия деректері",
    "km": "ទិន្នន័យមេឌៀ",
    "ko": "미디어 데이터",
    "kr": "미디어 데이터",
    "ku": "Daneyên medyayê",
    "ky": "Медиа маалыматтары",
    "lb": "Mediendaten",
    "lo": "ຂໍ້ມູນສື່",
    "lt": "Medijos duomenys",
    "lv": "Mediju dati",
    "mi": "Raraunga pāpāho",
    "mk": "Медиски податоци",
    "ml": "മീഡിയ ഡാറ്റ",
    "mn": "Медиа өгөгдөл",
    "mr": "मीडिया डेटा",
    "ms": "Data media",
    "my": "မီဒီယာဒေတာ",
    "nb": "Mediedata",
    "ne": "मिडिया डेटा",
    "nl": "Mediagegevens",
    "or": "ମିଡ଼ିଆ ଡାଟା",
    "pa": "ਮੀਡੀਆ ਡਾਟਾ",
    "pl": "Dane multimediów",
    "ps": "د رسنیو معلومات",
    "pt": "Dados de mídia",
    "ro": "Date media",
    "ru": "Данные медиа",
    "sa": "माध्यम डेटा",
    "si": "මාධ්‍ය දත්ත",
    "sk": "Dáta médií",
    "sl": "Podatki o medijih",
    "so": "Xogta warbaahinta",
    "sq": "Të dhënat e medias",
    "sr": "Подаци о медијима",
    "sv": "Mediedata",
    "sw": "Data ya vyombo vya habari",
    "ta": "ஊடகத் தரவு",
    "te": "మీడియా డేటా",
    "tg": "Маълумоти ВАО",
    "th": "ข้อมูลสื่อ",
    "tk": "Media maglumatlary",
    "tr": "Medya verisi",
    "ug": "مېدىيا سانلىق مەلۇماتى",
    "uk": "Дані медіа",
    "ur": "میدیا ڈیٹا",
    "uz": "Media ma'lumotlari",
    "vi": "Dữ liệu phương tiện",
    "zh-rCN": "媒体数据",
    "zh-rTW": "媒體資料",
    "zu": "Idatha yemidiya",
}


def escape(value: str) -> str:
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "\\'")


def main() -> None:
    dirs = sorted(
        d for d in os.listdir(RES)
        if d == "values" or d.startswith("values-")
    )
    assert len(dirs) == len(TRANSLATIONS), (len(dirs), len(TRANSLATIONS))
    for d in dirs:
        locale = "" if d == "values" else d[len("values-"):]
        assert locale in TRANSLATIONS, locale
        path = os.path.join(RES, d, "strings.xml")
        with open(path, "r", encoding="utf-8") as f:
            text = f.read()
        tag = f'<string name="{NAME}">'
        entry = f'    {tag}{escape(TRANSLATIONS[locale])}</string>\n'
        if tag in text:
            text = re.sub(
                r'    <string name="' + NAME + r'">.*?</string>\n',
                entry,
                text,
                count=1,
                flags=re.S,
            )
        else:
            assert "</resources>" in text, path
            text = text.replace("</resources>", entry + "</resources>", 1)
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
    print(f"updated {len(dirs)} locale files")


if __name__ == "__main__":
    main()
