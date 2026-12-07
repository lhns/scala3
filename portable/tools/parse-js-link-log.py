#!/usr/bin/env python3
"""Parse the Scala.js linker error log (sbt output) into JSON: one record per
missing symbol with its call chain. Usage: parse-js-link-log.py LOG OUT.json"""
import json, re, sys

def parse(path):
    recs, cur, in_inv = [], None, False
    for line in open(path, encoding='utf-8', errors='replace'):
        line = line.rstrip('\n')
        if not line.startswith('[error] '):
            continue
        t = line[8:]
        m = re.match(r'(Referring to non-existent (class|method)|Missing (class|method)|.*non-existent) (.*)$', t)
        if t.startswith('Referring to non-existent'):
            kind = 'class' if t.startswith('Referring to non-existent class') else 'method'
            sym = t.split(' ', 4)[4] if kind == 'class' else t.split('non-existent method ', 1)[1]
            cur = {'kind': kind, 'symbol': sym, 'chain': []}
            recs.append(cur); in_inv = False
        elif t.startswith('involving instantiated classes'):
            in_inv = True
        elif cur is not None and not in_inv and t.startswith('  '):
            cur['chain'].append(t.strip())
    return recs

if __name__ == '__main__':
    json.dump(parse(sys.argv[1]), open(sys.argv[2], 'w'), indent=1)
    print(len(parse(sys.argv[1])), 'errors')
