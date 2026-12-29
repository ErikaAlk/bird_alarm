import json
import sys
from pathlib import Path

import openpyxl

# 用法：uv run --with openpyxl python tools/update_names.py <IOC 多语言名录 xlsx>
# 官方文件下载页：https://www.worldbirdnames.org/new/ioc-lists/master-list-2/
target = Path(__file__).parent.parent / "app/src/main/assets/data/ioc_names.json"
rows = openpyxl.load_workbook(sys.argv[1], read_only=True)["List"].iter_rows(values_only=True)
header = [str(name or "") for name in next(rows)]
columns = [next(i for i, name in enumerate(header) if name.startswith("IOC_")), header.index("Chinese"), header.index("English")]

species = []
for row in rows:
    sci, cn, en = (str(row[i] or "").strip() for i in columns)
    if sci:
        species.append({"sci": sci, "display": cn or en, "cn": cn, "en": en})
target.write_text(json.dumps(species, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
print(f"{header[columns[0]]}：{len(species)} 种，{sum(not s['cn'] for s in species)} 种没有中文名")
