#!/usr/bin/env python3
"""
Generate test markdown files of various sizes for testing Rune editor.

Usage:
    python scripts/generate-test-files.py [--output-dir DIR] [--sizes SIZE1,SIZE2,...]

Examples:
    python scripts/generate-test-files.py
    python scripts/generate-test-files.py --sizes 10,100,500,1200,5000
    python scripts/generate-test-files.py --output-dir /tmp/test-files
"""

import argparse
import os
from pathlib import Path


MARKDOWN_CHUNK = '''# Heading Level 1

This is a paragraph with some **bold** and *italic* text. Here's a [link](https://example.com).

## Heading Level 2

- List item one
- List item two
- List item three

### Code Block

```python
def hello_world():
    print("Hello, World!")
```

> This is a blockquote with some content that spans multiple lines
> to make it more realistic and test the syntax highlighting.

---

'''


def generate_markdown_file(size_kb: int, output_dir: Path) -> Path:
    """Generate a markdown file of approximately the specified size."""
    filename = f"test-{size_kb}kb.md"
    filepath = output_dir / filename

    target_bytes = size_kb * 1024
    content = ""

    while len(content.encode("utf-8")) < target_bytes:
        content += MARKDOWN_CHUNK

    # Trim to approximate target size
    content_bytes = content.encode("utf-8")[:target_bytes]
    content = content_bytes.decode("utf-8", errors="ignore")

    filepath.write_text(content, encoding="utf-8")

    actual_size = filepath.stat().st_size
    print(f"  {filename}: {actual_size:,} bytes ({actual_size/1024:.1f} KB)")

    return filepath


def main():
    parser = argparse.ArgumentParser(
        description="Generate test markdown files of various sizes"
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path(__file__).parent.parent / "test-files",
        help="Output directory for generated files (default: test-files/)"
    )
    parser.add_argument(
        "--sizes",
        type=str,
        default="10,100,500,1200",
        help="Comma-separated list of sizes in KB (default: 10,100,500,1200)"
    )

    args = parser.parse_args()

    # Parse sizes
    sizes = [int(s.strip()) for s in args.sizes.split(",")]

    # Create output directory
    args.output_dir.mkdir(parents=True, exist_ok=True)

    print(f"Generating {len(sizes)} test files in {args.output_dir}/")
    print()

    generated_files = []
    for size_kb in sizes:
        filepath = generate_markdown_file(size_kb, args.output_dir)
        generated_files.append(filepath)

    print()
    print("Done. To push to emulator:")
    print()
    for filepath in generated_files:
        print(f"  adb push {filepath} /sdcard/Download/")


if __name__ == "__main__":
    main()
