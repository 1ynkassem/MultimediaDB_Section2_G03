"""Create an evidence-oriented manual checklist for the SIX MDIP GUI steps.

Run once: python make_gui_checklist.py
Preserves existing file so it does not erase your progress.
"""
from pathlib import Path
import csv

ROWS = [
('G01','Startup','Launch GUI from project root','Six tabs load; no exception; library refreshes','READ_ONLY'),
('G02','Choose','Click NEXT without choosing a file','Clear warning, no image record','READ_ONLY'),
('G03','Choose','Choose valid JPEG with supported single object','Preview and source dimensions appear','READ_ONLY'),
('G04','Choose','Choose corrupted JPEG from fixtures','Readable rejection; no DB image created','READ_ONLY'),
('G05','Choose','Choose zero-byte PNG from fixtures','Readable rejection; no DB image created','READ_ONLY'),
('G06','Choose','Choose tiny 1x1 PNG from fixtures','No crash; accepted and safely resized OR rejected clearly','READ_ONLY'),
('G07','Choose','Choose wide/portrait/RGBA/grayscale fixtures','640x640 RGB with correct proportions OR clear rejection','READ_ONLY'),
('G08','Detect','Detect a new correctly recognized dog/zebra photo','New CLEAN ID, top YOLO result, confidence and boxes stored','WRITES_DB'),
('G09','Detect','After detection confirm actual label in library','HUMAN CONFIRMED source retained separate from YOLO top','WRITES_DB'),
('G10','Detect','Choose image with <60% YOLO confidence','UNKNOWN/unverified; cannot use as trusted clean attack source','WRITES_DB'),
('G11','Detect','Try visually incorrect human label','Model-vs-human mismatch blocks attack eligibility','WRITES_DB'),
('G12','Attack','Open Attack without selecting clean source','Action blocked with explanation, no new attack','READ_ONLY'),
('G13','Attack','Enter target absent from clean verified reference library','Eligible references = 0; clear message','READ_ONLY'),
('G14','Attack','Select verified target and run targeted attack','ID saved; seed, epsilon, steps, target and source status logged','WRITES_DB'),
('G15','Attack','Run attack that does not reach selected target','Reports failed targeted flip, not a false success','WRITES_DB'),
('G16','Attack','Immediately after attack check descriptor index','No new missing descriptor WITHOUT manual sync (known risk)','READ_ONLY'),
('G17','Diagnose','Diagnose selected poisoned image 36','Uses clean parent 33 and logs 2 signals','WRITES_DB'),
('G18','Diagnose','Diagnose selected poisoned image 52','Uses clean parent 49; evidence-driven result','WRITES_DB'),
('G19','Diagnose','Diagnose clean or unpaired image','Does not falsely assert definite adversarial status','WRITES_DB'),
('G20','Restore','Preview 7 filter settings on poisoned image 52','Seven candidates, 7 logged confidences and recovery flags','WRITES_RESULTS'),
('G21','Restore','Save verified recovery for poisoned test image','Only if verified: restored child, parent, filter log and YOLO detection','WRITES_DB'),
('G22','Restore','Try save when no filter recovers source class','No RESTORED record created; clear explanation','WRITES_RESULTS'),
('G23','Restore','Immediately after saving restoration check descriptors','No missing descriptor WITHOUT manual sync (known risk)','READ_ONLY'),
('G24','Library','Filter CLEAN, POISONED, RESTORED and FLAGGED','Only matching rows visible; no status corruption','READ_ONLY'),
('G25','Library','Search zebra and ZEBRA by text','Case-insensitive correct text retrieval','READ_ONLY'),
('G26','Library','Select image 49 and click CBIR: FIND SIMILAR','Nearest neighbors listed; query image similarity near 1','READ_ONLY'),
('G27','Library','SHOW LINEAGE on image 53','53 -> 52 -> 49, with correct statuses','READ_ONLY'),
('G28','Library','REFRESH + APPLY FILTER + RECHECK SELECTED WITH YOLO','Refresh/filter work; recheck creates detector audit not new image','WRITES_DB'),
('G29','Library','DATABASE AUDIT + READ-ONLY SELF TEST','No errors; image, detection and descriptors consistent','READ_ONLY'),
('G30','Library','SYNC DESCRIPTORS twice','First sync repairs gaps, second sync makes no changes','WRITES_DB'),
('G31','Safety','Use no selected row then click lineage/search/confirmation','Clear warning, no crash','READ_ONLY'),
('G32','Safety','Use text like test; DROP TABLE images; in search field','Treated as text input; no SQL mutation','READ_ONLY'),
('G33','Safety','Cancel file selection or attack confirmation','Does not create an image or attack record','READ_ONLY'),
('G34','Safety','Relaunch GUI after new tests','Database still readable; latest status/lineage stable','READ_ONLY'),
('G35','Morphology','Open contour and processing outputs: Sobel, Laplacian, opening, closing','All operators produced images; contours and ordered filter logs inspected','READ_ONLY'),
('G36','CLI input','Try epsilon 0/9 and steps 0/101 with clean source+trusted reference','Clear rejection before any new attacked image record','READ_ONLY'),
]

HEADERS=['id','stage','test_action','expected_result','writes','status','observed_result','evidence_file']

def main():
    dest=Path(__file__).resolve().parents[2]/'java_code/docs/GUI_ACCEPTANCE.csv'
    if dest.exists():
        print(f'Existing {dest} preserved. Edit status PASS/FAIL/BLOCKED/SKIP when tests finish.')
        return
    with dest.open('w',newline='',encoding='utf-8-sig') as fp:
        w=csv.DictWriter(fp,fieldnames=HEADERS)
        w.writeheader()
        for id,stage,action,expected,writes in ROWS:
            w.writerow(dict(id=id,stage=stage,test_action=action,expected_result=expected,
                            writes=writes,status='PENDING',observed_result='',evidence_file=''))
    print(f'Created {dest} with {len(ROWS)} manual test cases. NOTHING is marked PASS automatically.')

if __name__=='__main__':main()
