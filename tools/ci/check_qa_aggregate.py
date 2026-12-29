#!/usr/bin/env python3
"""Fail closed unless the precise expected Android 11 QA jobs succeeded."""
import json
import os
import sys
import unittest
from pathlib import Path

BUILD = 'Build shared APKs and all unit tests'
REUSE = 'Verify and reuse exact shared APKs'
NATIVE = 'Android 11 / '
PLACEHOLDER = NATIVE + '${{ matrix.shard }}'
FULL = ('native', 'auto-reply', 'launch', 'reopen', 'menu', 'hide', 'keys',
        'password-initial', 'password-changes', 'password-lockout', 'keywords',
        'schedules', 'whitelist-projection', 'whitelist-restoration', 'blacklist',
        'backup', 'incoming-stress', 'incoming-mms', 'routes-media')


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def plan(shards, keys=False, last=False):
    if shards:
        require(not keys and not last, 'Quick mode cannot reuse a full run')
        require(isinstance(shards, list) and shards == [n for n in FULL if n in shards],
                'Invalid selected group inventory')
        return tuple(shards)
    if keys:
        return ('quick-keys',)
    if last:
        return ('quick-last',)
    return FULL


def latest_jobs(pages, expected, builder, run_id, head):
    required = {builder, *(NATIVE + name for name in expected)}
    latest = {}
    seen = {}
    require(isinstance(pages, list) and bool(pages), 'Missing paginated job result')
    for page in pages:
        for job in page['jobs']:
            name = job['name']
            if name not in (BUILD, REUSE) and not name.startswith(NATIVE):
                continue
            require(job['run_id'] == run_id and job['head_sha'] == head,
                    'Job from another run or source commit')
            require(isinstance(job['run_attempt'], int) and job['run_attempt'] > 0 and
                    isinstance(job['id'], int) and job['id'] > 0, 'Invalid job identity')
            rank = (job['run_attempt'], job['id'])
            key = (name, job['run_attempt'])
            require(key not in seen or seen[key] == job, 'Duplicate named job in the same attempt: ' + name)
            seen[key] = job
            old = latest.get(name)
            if old is None or rank > (old['run_attempt'], old['id']):
                latest[name] = job
    build = latest.get(builder)
    stale = latest.get(PLACEHOLDER)
    # A failed earlier build can leave a skipped unexpanded matrix placeholder.
    # Only a strictly newer successful build can supersede it.
    if (stale and build and stale['status'] == 'completed' and stale['conclusion'] == 'skipped' and
            stale['run_attempt'] < build['run_attempt'] and build['status'] == 'completed' and
            build['conclusion'] == 'success'):
        del latest[PLACEHOLDER]
    require(set(latest) == required,
            'Unexpected/missing jobs: extra=%s missing=%s' % (sorted(set(latest)-required), sorted(required-set(latest))))
    require(all(j['status'] == 'completed' for j in latest.values()), 'Incomplete required job')
    require(latest[builder]['conclusion'] == 'success', 'Exact shared APK build/reuse did not succeed')
    return latest


def prior_failed(pages, run_id, head):
    latest = latest_jobs(pages, FULL, BUILD, run_id, head)
    require(all(latest[NATIVE+n]['conclusion'] in ('success', 'failure') for n in FULL),
            'Prior run had skipped, cancelled or incomplete native groups')
    failed = [n for n in FULL if latest[NATIVE+n]['conclusion'] == 'failure']
    require(bool(failed), 'Prior full run has no failed native group')
    return failed


def verify(pages, run_id, head, selected, reused, provided_plan):
    require(bool(selected) == reused, 'Missing/unexpected selected groups')
    expected = plan(selected)
    require(tuple(provided_plan) == expected, 'Declared matrix does not match required groups')
    latest = latest_jobs(pages, expected, REUSE if reused else BUILD, run_id, head)
    require(all(j['conclusion'] == 'success' for j in latest.values()), 'A required QA group did not pass')
    print('Verified exact successful shared APKs and native groups:', ', '.join(expected))


class AggregateTests(unittest.TestCase):
    def rows(self, groups=FULL, builder=BUILD):
        return [{'jobs': [dict(name=name, id=i+1, run_attempt=1, run_id=12, head_sha='head',
                                status='completed', conclusion='success')
                          for i, name in enumerate((builder, *(NATIVE+n for n in groups)))]}]

    def current(self, rows, selected=None, declared=None):
        verify(rows, 12, 'head', selected or [], selected is not None,
               declared if declared is not None else selected or FULL)

    def test_full_and_reuse_success(self):
        self.current(self.rows())
        self.current(self.rows(('incoming-mms',), REUSE), ['incoming-mms'])
        self.assertEqual(plan([], True, True), ('quick-keys',))
        self.assertEqual(plan([], False, True), ('quick-last',))

    def test_failed_skipped_missing_extra_identity_and_duplicate(self):
        for index in (0, -1):
            for outcome in ('failure', 'cancelled', 'skipped', None):
                rows = self.rows()
                rows[0]['jobs'][index]['conclusion'] = outcome
                with self.assertRaises(ValueError): self.current(rows)
        rows = self.rows()
        rows[0]['jobs'].pop()
        with self.assertRaises(ValueError): self.current(rows)
        for change in ({'name': NATIVE+'quick-keys'}, {'id': 999}, {'head_sha': 'bad'}, {'run_id': 3}):
            rows = self.rows()
            rows[0]['jobs'].append(dict(rows[0]['jobs'][-1], **change))
            with self.assertRaises(ValueError): self.current(rows)
        with self.assertRaises(ValueError): self.current(self.rows(), declared=FULL[:-1])

    def test_latest_attempt_and_placeholder(self):
        rows = self.rows()
        rows[0]['jobs'][-1]['conclusion'] = 'failure'
        rows.append({'jobs': [dict(rows[0]['jobs'][-1], id=999, run_attempt=2, conclusion='success')]})
        self.current(rows)
        rows[1]['jobs'][0]['conclusion'] = 'failure'
        with self.assertRaises(ValueError): self.current(rows)
        rows = self.rows()
        rows[0]['jobs'][0]['run_attempt'] = 2
        rows[0]['jobs'].append(dict(rows[0]['jobs'][0], name=PLACEHOLDER, id=999, run_attempt=1, conclusion='skipped'))
        self.current(rows)
        rows[0]['jobs'][-1]['run_attempt'] = 2
        with self.assertRaises(ValueError): self.current(rows)

    def test_prior_exact_inventory_and_retest_only_failed(self):
        rows = self.rows()
        rows[0]['jobs'][-1]['conclusion'] = 'failure'
        selected = prior_failed(rows, 12, 'head')
        self.assertEqual(selected, [FULL[-1]])
        self.current(self.rows(selected, REUSE), selected)
        with self.assertRaises(ValueError): self.current(self.rows(FULL, REUSE), selected)
        rows[0]['jobs'][-2]['conclusion'] = 'skipped'
        with self.assertRaises(ValueError): prior_failed(rows, 12, 'head')
        with self.assertRaises(ValueError): prior_failed(self.rows(), 12, 'head')
        with self.assertRaises(ValueError): plan([FULL[-1], FULL[-1]])
        with self.assertRaises(ValueError): plan(['quick-last'])


def main():
    mode = sys.argv[1]
    if mode == '--self-test':
        unittest.main(argv=[sys.argv[0]])
    elif mode == 'plan':
        print(json.dumps(plan(json.loads(os.environ.get('SELECTED') or '[]'),
                              os.environ.get('QUICK_KEYS') == 'true', os.environ.get('QUICK_LAST') == 'true'), separators=(',', ':')))
    else:
        pages = json.loads(Path(sys.argv[2]).read_text())
        run_id, head = int(sys.argv[3]), sys.argv[4]
        if mode == 'prior':
            print(json.dumps(prior_failed(pages, run_id, head), separators=(',', ':')))
        elif mode == 'verify':
            verify(pages, run_id, head, json.loads(os.environ.get('SELECTED') or '[]'),
                   os.environ['REUSED'] == 'true', json.loads(os.environ['PLAN']))
        else:
            raise ValueError('Unknown aggregate mode')


if __name__ == '__main__':
    main()
