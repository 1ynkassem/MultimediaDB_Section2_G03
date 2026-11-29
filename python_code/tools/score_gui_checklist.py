"""Summarize the actual human-entered GUI acceptance CSV. No DB writes."""
from pathlib import Path
from collections import Counter
import csv,sys
p=Path(__file__).resolve().parents[2]/'java_code/docs/GUI_ACCEPTANCE.csv'
if not p.is_file():
    print('Run python make_gui_checklist.py first');sys.exit(2)
with p.open(encoding='utf-8-sig',newline='') as fp:rows=list(csv.DictReader(fp))
valid={'PENDING','PASS','FAIL','BLOCKED','SKIP'}
counts=Counter()
for r in rows:
    v=r['status'].strip().upper()
    if v not in valid:
        print('Invalid GUI status:',r['id'],v);sys.exit(2)
    counts[v]+=1
lines=['# MDIP GUI acceptance', '',
       f"**Progress:** {counts['PASS']}/{len(rows)} passed; {counts['FAIL']} failed; {counts['BLOCKED']} blocked; {counts['SKIP']} skipped; {counts['PENDING']} pending.",
       '', '| Test | Status | Observed | Evidence |', '|---|---|---|---|']
for r in rows:
    obs=(r['observed_result'] or '').replace('|','/').replace('\n',' ')
    lines.append(f"| {r['id']} {r['stage']} | {r['status']} | {obs or '-'} | {r['evidence_file'] or '-'} |")
lines += ['', '## Conclusion', 'PASS only when you performed the action and observed the expected result.',
          'PENDING, BLOCKED and SKIP mean not verified; they cannot count as passes.',
          'Unsuccessful attacks or abstentions are valid algorithm results, not automatically software bugs.']
out=(Path(__file__).resolve().parents[2]/'python_code/results/qa/gui_acceptance_report.md')
out.parent.mkdir(parents=True,exist_ok=True)
out.write_text('\n'.join(lines),encoding='utf-8')
print(lines[2]); print('Report:',out)
