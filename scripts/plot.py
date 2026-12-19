#!/usr/bin/env python3
"""Plot target (Poweramp biquad cascade) vs realized (DynamicsProcessing staircase)."""
import json, math, sys

rep = json.load(open(sys.argv[1] if len(sys.argv) > 1 else "fit_report.json"))
freqs = rep["freqs"]; target = rep["target_db"]; realized = rep["realized_db"]

W, H = 1000, 520
L, R, T, B = 70, 20, 40, 50
fmin, fmax = 20.0, 24000.0
dbmin, dbmax = -35.0, 35.0

def x(f):
    f = max(f, fmin)
    return L + (math.log10(f) - math.log10(fmin)) / (math.log10(fmax) - math.log10(fmin)) * (W - L - R)

def y(db):
    db = max(dbmin, min(dbmax, db))
    return T + (dbmax - db) / (dbmax - dbmin) * (H - T - B)

def poly(vals, step=1):
    pts = []
    for i in range(0, len(freqs), step):
        f = freqs[i]
        if f < fmin or f > fmax: continue
        pts.append(f"{x(f):.1f},{y(vals[i]):.1f}")
    return " ".join(pts)

grid = []
for f in [20, 30, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000]:
    gx = x(f)
    grid.append(f'<line x1="{gx:.1f}" y1="{T}" x2="{gx:.1f}" y2="{H-B}" stroke="#2a2a2a"/>')
    label = f"{f//1000}k" if f >= 1000 else str(f)
    grid.append(f'<text x="{gx:.1f}" y="{H-B+18}" fill="#888" font-size="12" text-anchor="middle">{label}</text>')
for db in range(-30, 31, 10):
    gy = y(db)
    grid.append(f'<line x1="{L}" y1="{gy:.1f}" x2="{W-R}" y2="{gy:.1f}" stroke="{"#3a3a3a" if db==0 else "#2a2a2a"}"/>')
    grid.append(f'<text x="{L-8}" y="{gy+4:.1f}" fill="#888" font-size="12" text-anchor="end">{db:+d}</text>')

bands = []
for b in rep["bands"][:-1]:
    bx = x(b["cutoff_hz"])
    bands.append(f'<line x1="{bx:.1f}" y1="{T}" x2="{bx:.1f}" y2="{H-B}" stroke="#333" stroke-dasharray="2,4"/>')

svg = f'''<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" font-family="sans-serif">
<rect width="{W}" height="{H}" fill="#161616"/>
<text x="{L}" y="24" fill="#eee" font-size="16">MiniEQ: пресет Poweramp (точная кривая) vs системный EQ (аппроксимация)</text>
{''.join(grid)}
{''.join(bands)}
<polyline points="{poly(realized)}" fill="none" stroke="#ffb74d" stroke-width="1.6"/>
<polyline points="{poly(target)}" fill="none" stroke="#4dd0e1" stroke-width="2"/>
<rect x="{W-330}" y="{T+6}" width="310" height="52" fill="#202020" rx="6"/>
<line x1="{W-318}" y1="{T+24}" x2="{W-288}" y2="{T+24}" stroke="#4dd0e1" stroke-width="2"/>
<text x="{W-280}" y="{T+28}" fill="#ccc" font-size="12">Poweramp biquad cascade (цель)</text>
<line x1="{W-318}" y1="{T+44}" x2="{W-288}" y2="{T+44}" stroke="#ffb74d" stroke-width="2"/>
<text x="{W-280}" y="{T+48}" fill="#ccc" font-size="12">DynamicsProcessing ({rep["band_count"]} полос, bin {rep["bin_width_hz"]:.1f} Гц)</text>
<text x="{W-R}" y="{H-8}" fill="#777" font-size="12" text-anchor="end">макс. ошибка {rep["max_error_db"]:.2f} дБ · RMS {rep["rms_error_db"]:.2f} дБ · Гц</text>
</svg>'''
out = sys.argv[2] if len(sys.argv) > 2 else "response.svg"
open(out, "w").write(svg)
print("wrote", out, "| max err %.3f dB, rms %.3f dB, bands %d" % (rep["max_error_db"], rep["rms_error_db"], rep["band_count"]))