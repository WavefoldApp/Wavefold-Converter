import struct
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


if __name__ == '__main__':
    unittest.main()
