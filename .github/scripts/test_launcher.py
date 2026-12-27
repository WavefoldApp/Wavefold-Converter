import struct
import re
import unittest
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
ANDROID = '{http://schemas.android.com/apk/res/android}'


def png_size(path):
    with path.open('rb') as stream:
        head = stream.read(24)
    assert head[:8] == b'\x89PNG\r\n\x1a\n' and head[12:16] == b'IHDR'
    return struct.unpack('>II', head[16:24])


class LauncherTests(unittest.TestCase):
    def test_manifest_uses_converter_icon(self):
        app = ElementTree.parse(ROOT / 'app/src/main/AndroidManifest.xml').find('application')
        self.assertEqual(app.get(ANDROID + 'icon'), '@mipmap/ic_converter')

    def test_all_launcher_densities_have_correct_dimensions(self):
        for density, size in [('mdpi', 48), ('hdpi', 72), ('xhdpi', 96), ('xxhdpi', 144), ('xxxhdpi', 192)]:
            with self.subTest(density=density):
                self.assertEqual(png_size(ROOT / f'app/src/main/res/mipmap-{density}/ic_converter.png'), (size, size))
        w, h = png_size(ROOT / 'artwork/launcher-icon.png')
        self.assertEqual(w, h)
        self.assertGreaterEqual(w, 512)


    def test_all_locale_strings_are_complete(self):
        res = ROOT / "app/src/main/res"

        def strings(directory):
            result = {}
            for path in sorted(directory.glob("*.xml")):
                for node in ElementTree.parse(path).getroot().findall("string"):
                    key = node.attrib["name"]
                    self.assertNotIn(key, result, f"{directory.name}: duplicate {key}")
                    result[key] = node
            return result

        primary = strings(res / "values")
        localized = {
            key: node for key, node in primary.items()
            if node.get("translatable") != "false"
        }
        self.assertEqual(primary["app_name"].get("translatable"), "false")
        for directory in sorted(res.glob("values-*")):
            with self.subTest(locale=directory.name):
                translated = strings(directory)
                self.assertEqual(set(translated), set(localized))
                for key, node in localized.items():
                    expected = sorted(re.findall(r"%\d+\$[ds]", node.text or ""))
                    actual = sorted(re.findall(r"%\d+\$[ds]", translated[key].text or ""))
                    self.assertEqual(expected, actual, f"{directory.name}/{key}")
                    self.assertTrue((translated[key].text or "").strip())


if __name__ == '__main__':
    unittest.main()
