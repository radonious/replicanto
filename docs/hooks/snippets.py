"""Вставляет проверяемые примеры Java и Kotlin в быстрый старт."""
from pathlib import Path


SOURCE_ROOT = Path(__file__).resolve().parents[2] / "examples" / "quickstart" / "src" / "main"
PACKAGE_PATH = Path("io/github/radonious/replicanto/consumer")


def on_page_markdown(markdown, *, page, **kwargs):
    if page.file.src_uri != "getting-started.md":
        return markdown

    for language, source in (("kotlin", "QuickStart.kt"), ("java", "QuickStartJava.java")):
        marker = f"<!-- quick-start:{language} -->"
        if markdown.count(marker) != 1:
            raise ValueError(f"В getting-started.md требовался один маркер {marker}")
        content = (SOURCE_ROOT / language / PACKAGE_PATH / source).read_text(encoding="utf-8").rstrip()
        markdown = markdown.replace(marker, f"```{language}\n{content}\n```")
    return markdown
