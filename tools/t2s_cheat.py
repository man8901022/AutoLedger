# -*- coding: utf-8 -*-
"""将 TOTK 模拟器 cheat 文件中的繁体中文转换为简体中文。
只转换中文片段，十六进制代码与英文标识原样保留。
"""
import re
import shutil
import sys
from opencc import OpenCC

SRC = r"J:\wgzl\mods\0100F2C0115B6000\cheats\277178B7DBA1B6D4.txt"

cc = OpenCC("t2s")
# 仅匹配连续的 CJK 统一表意文字（含扩展A）片段
CJK = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]+")


def conv_line(line: str) -> str:
    return CJK.sub(lambda m: cc.convert(m.group(0)), line)


def main():
    with open(SRC, "r", encoding="utf-8", newline="") as f:
        raw = f.read()

    nl = "\r\n" if "\r\n" in raw else "\n"
    lines = raw.replace("\r\n", "\n").split("\n")

    out = []
    changed = 0
    for ln in lines:
        new = conv_line(ln)
        if new != ln:
            changed += 1
        out.append(new)

    new_raw = "\n".join(out)
    if nl == "\r\n":
        new_raw = new_raw.replace("\n", "\r\n")

    # 备份原文件
    shutil.copyfile(SRC, SRC + ".bak")

    with open(SRC, "w", encoding="utf-8", newline="") as f:
        f.write(new_raw)

    print(f"共 {len(lines)} 行，修改 {changed} 行")
    print(f"已备份: {SRC}.bak")


if __name__ == "__main__":
    sys.exit(main())
