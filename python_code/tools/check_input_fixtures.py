"""Reference-only file preflight; validates fixture integrity, NOT Java GUI integration."""
from pathlib import Path
from PIL import Image, ImageOps, UnidentifiedImageError
from collections import Counter
import csv
import sys

ROOT = (Path(__file__).resolve().parents[2]/'python_code/results/qa/input_fixtures')
MANIFEST = ROOT / 'manifest.csv'
OUT = (Path(__file__).resolve().parents[2]/'python_code/results/qa/edgecases')
OUT.mkdir(parents=True, exist_ok=True)

def reference_prepare(path: Path) -> Image.Image:
    # Analog of Java GUI 640x640 RGB letterbox. The Java GUI remains a manual acceptance test.
    with Image.open(path) as im:
        im.load()
        im = im.convert('RGB')
        w, h = im.size
        if w <= 0 or h <= 0:
            raise ValueError('Invalid dimensions')
        scale = min(640/w, 640/h)
        new_size = (max(1,round(w*scale)),max(1,round(h*scale)))
        out = Image.new('RGB',(640,640),(114,114,114))
        # The user's GUI uses bilinear (Image.SCALE_SMOOTH is for preview only).
        scaled=im.resize(new_size, resample=Image.Resampling.BILINEAR)
        out.paste(scaled, ((640-new_size[0])//2,(640-new_size[1])//2))
    return out


def main():
    if not MANIFEST.is_file():
        print('ERROR: Generate fixtures first: python generate_input_fixtures.py')
        return 2
    rows=[]
    with MANIFEST.open(encoding='utf-8-sig',newline='') as fp:
        cases=list(csv.DictReader(fp))
    for case in cases:
        path=ROOT/case['file']
        expectation=case['kind']
        observed=''; passed=False
        try:
            with Image.open(path) as im:
                im.verify()
            if path.suffix.lower()=='.txt':
                raise ValueError('Extension disallowed')
            output=reference_prepare(path)
            assert output.mode=='RGB' and output.size==(640,640)
            observed='PIL_OPENED_AND_REFERENCE_640_RGB'
            passed=expectation=='VALID_IMAGE'
        except (UnidentifiedImageError,OSError,ValueError,AssertionError) as exc:
            observed='REJECTED_' + type(exc).__name__
            passed=expectation=='INVALID_IMAGE'
        rows.append({'file':case['file'],'expected_kind':expectation,'result':observed,
                     'status':'PASS' if passed else 'FAIL',
                     'note':'This checks Python/PIL fixtures only, NOT Java ImageIO or GUI.'})
        print(f"{rows[-1]['status']:>4} | {case['file']:<28} | {observed}")
    with (OUT/'fixture_preflight.csv').open('w',newline='',encoding='utf-8-sig') as fp:
        w=csv.DictWriter(fp,fieldnames=list(rows[0]));w.writeheader();w.writerows(rows)
    failures=sum(x['status']=='FAIL' for x in rows)
    (OUT/'SUMMARY.txt').write_text(
        f'Python fixture preflight: {len(rows)-failures}/{len(rows)} PASS, {failures} FAIL\n'
        'NOT equivalent to Java GUI tests. Open each fixture with the GUI where applicable.\n',
        encoding='utf-8')
    print(f'\nPython reference preflight: {len(rows)-failures}/{len(rows)} PASS; {failures} FAIL.')
    return int(failures>0)

if __name__=='__main__':raise SystemExit(main())
