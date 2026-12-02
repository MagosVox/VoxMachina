# Vox Machina
# Copyright (C) 2026 MagosVox
#
# This file is part of Vox Machina. Vox Machina is free software: you can
# redistribute it and/or modify it under the terms of the GNU General
# Public License, version 3 only, as published by the Free Software
# Foundation, with the additional terms and the additional permission in
# ADDITIONAL-TERMS.md.
#
# Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
# warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# SPDX-License-Identifier: GPL-3.0-only

import json,sys,statistics as st
OLD=json.load(open(sys.argv[1]));NEW=json.load(open(sys.argv[2]))
def idx(d): return {(p['src'],p['tgt']):p for p in d['pairs']}
o,n=idx(OLD),idx(NEW)
print("pairs old/new",len(o),len(n),"missing in new",sorted(set(o)-set(n))[:10])
def pct(v,q):
    v=sorted(v);return v[min(len(v)-1,int(round(q*(len(v)-1))))]
def stats(v): return f"min {min(v):.3f} med {st.median(v):.3f} p90 {pct(v,.9):.3f} max {max(v):.3f}"
print("\n== cost ratio Engine/peer ==")
for m in ["E0","E1","E2","E3"]:
    for nm,idxd in (("OLD",o),("NEW",n)):
        r=[p['modes'][m]['ratio'] for p in idxd.values() if m in p['modes'] and p['modes'][m].get('ratio') is not None]
        print(m,nm,f"min {min(r):.3f} med {st.median(r):.3f} max {max(r):.3f} >1: {sum(x>1 for x in r)}/{len(r)}")
print("\n== create_ms_median ==")
for m in ["E0","E1","E2","E3"]:
    for nm,idxd in (("OLD",o),("NEW",n)):
        r=[p['modes'][m]['create_ms_median'] for p in idxd.values() if m in p['modes']]
        print(m,nm,stats(r))
rows=[(p['modes'][m]['create_ms_median'],o[k]['modes'][m]['create_ms_median'] if k in o else None,k,m) for k,p in n.items() for m in p['modes']]
rows.sort(reverse=True)
print("\ntop 15 NEW create_ms (NEW, OLD):")
for a,b,k,m in rows[:15]: print(f"  {k[0]}->{k[1]} {m}: NEW {a:.1f}  OLD {b:.1f}")
print("\nnamed:")
fam=[(11025,32000),(44100,48000),(48000,44100),(88200,96000),(96000,88200)]
for k in fam:
    for m in ["E0","E1","E2","E3"]:
        if k in n:
            a=n[k]['modes'][m]['create_ms_median'];b=o[k]['modes'][m]['create_ms_median']
            print(f"  {k[0]}->{k[1]} {m}: NEW {a:.1f}  OLD {b:.1f}  x{a/b:.2f}")
print("\nerrors/failed:")
bad=0
for k,p in n.items():
    for m in ["E0","E1","E2","E3"]:
        md=p['modes'].get(m)
        if not md or md.get('miss') or md.get('ratio') is None or not md.get('ns_median'): print(" ",k,m,md and {x:md[x] for x in md if x in('miss','ratio')});bad+=1
print(" count",bad)
print("freq old",OLD['freq'],"new",NEW['freq'],"wall",NEW['wall_seconds'])
print("fkhz_before/after new:",sorted({p['fkhz_before'] for p in n.values()}),sorted({p['fkhz_after'] for p in n.values()}))
