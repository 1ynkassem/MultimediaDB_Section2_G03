"""Generate deterministic input fixtures for safe upload tests. NO SQLite changes.

Run: python generate_input_fixtures.py
These are NOT recognition-accuracy samples. Test the actual Java GUI separately.
"""
from pathlib import Path
from PIL import Image
import csv
import random

OUT = (Path(__file__).resolve().parents[2]/'python_code/results/qa/input_fixtures')
OUT.mkdir(parents=True, exist_ok=True)
items = []

def store(name, obj, meaning):
    path = OUT / name
    obj.save(path)
    items.append([name, 'VALID_IMAGE', meaning])

store('01_rgb_1x1.png', Image.new('RGB', (1,1), (90,110,140)), 'Tiny valid RGB; must not crash')
store('02_rgb_16x16.png', Image.new('RGB', (16,16), (5,240,70)), 'Tiny square')
store('03_rgb_square_640.png', Image.new('RGB', (640,640), 'white'), 'Blank white; no object detection expected')
store('04_rgb_black_640.png', Image.new('RGB', (640,640), 'black'), 'Blank black; no confident object expected')
store('05_portrait_320x640.png', Image.new('RGB',(320,640),(20,160,225)), 'Portrait; letterbox no stretch')
store('06_wide_2048x128.png', Image.new('RGB',(2048,128),(190,70,15)), 'Extreme panorama; letterbox')
store('07_rgba_transparency.png', Image.new('RGBA',(256,256),(255,0,0,80)), 'Alpha-mode conversion or explicit rejection')
store('08_grayscale.png', Image.new('L',(256,256),142), 'Grayscale conversion or explicit rejection')
store('09_palette.png', Image.new('P',(256,256)), 'Paletted conversion or explicit rejection')
store('10_16bit_gray.png', Image.new('I;16',(256,256)), '16-bit PNG conversion or explicit rejection')
store('11_jpg.jpg', Image.new('RGB',(400,250),(60,130,210)), 'Standard JPEG')
store('12_bmp.bmp', Image.new('RGB',(400,250),(60,130,210)), 'Standard BMP (GUI picker lists bmp)')
store('13_cmyk.jpg', Image.new('CMYK',(100,100),(0,30,100,20)), 'CMYK input conversion or explicit rejection')
store('14_tall_32x4096.png', Image.new('RGB',(32,4096),(20,240,120)), 'Very tall, valid')
for filename, content, label in [
    ('15_fake_jpeg.jpg', b'NOT_A_JPEG_IMAGE', 'Corrupt JPEG must be rejected'),
    ('16_empty_png.png', b'', 'Zero-byte PNG must be rejected'),
    ('17_truncated_png.png', b'\x89PNG\r\n\x1a\n\x00', 'Truncated PNG must be rejected'),
    ('18_plain_text.txt', b'hello world', 'Wrong extension/type rejected by GUI picker'),
]:
    (OUT / filename).write_bytes(content)
    items.append([filename, 'INVALID_IMAGE', label])
with (OUT/'manifest.csv').open('w',newline='',encoding='utf-8-sig') as f:
    w=csv.writer(f); w.writerow(['file','kind','manual_GUI_expectation']); w.writerows(items)
print(f'Generated {len(items)} fixtures at {OUT}')
print('IMPORTANT: This script only CREATES files. Check Java behavior in the GUI.')
