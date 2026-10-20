// Tests for the client build version (#251). Run: `pnpm client-version:test`.
//
// Two layers: the precedence as a pure table, then rule 3 against a REAL repository, because what
// git reports for tags is the part that was wrong in the first design (`describe --exact-match`
// reports the newest of two tags on one commit, not the one checked out).
import { test, describe } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  DEV_VERSION,
  PLACEHOLDER,
  assertClientVersion,
  clientVersion,
  execWithVersion,
  readGit,
  resolveClientVersion,
} from './client-version.mjs';

const clean = (tags) => ({ tags, dirty: false });

describe('resolveClientVersion: the precedence', () => {
  test('an explicit SC_CLIENT_VERSION wins over an untagged, unstamped build', () => {
    assert.equal(
      resolveClientVersion({ env: '0.1.7', packageVersion: PLACEHOLDER, git: clean([]) }),
      '0.1.7'
    );
  });

  // A releaser's shell still exporting the value from following the consumer guide.
  test('an explicit value contradicting a stamped package.json is refused', () => {
    assert.throws(
      () => resolveClientVersion({ env: '0.1.2', packageVersion: '0.1.3', git: clean([]) }),
      /package\.json is stamped 0\.1\.3/
    );
    assert.equal(
      resolveClientVersion({ env: '0.1.3', packageVersion: '0.1.3', git: clean([]) }),
      '0.1.3'
    );
  });

  test('an EMPTY SC_CLIENT_VERSION is unset, not a version', () => {
    assert.equal(
      resolveClientVersion({ env: '', packageVersion: PLACEHOLDER, git: clean([]) }),
      DEV_VERSION
    );
  });

  // The release build: package.json stamped, HEAD not tagged yet. Rule 2 before rule 3 is what makes
  // this right; swapping them is caught by the next case too, where both apply and disagree.
  test('a stamped package.json is the release build, with no tag needed', () => {
    assert.equal(resolveClientVersion({ packageVersion: '0.1.4', git: clean([]) }), '0.1.4');
  });

  test('the stamp wins over a tag (rule 2 before rule 3)', () => {
    assert.equal(
      resolveClientVersion({ packageVersion: '0.1.4', git: clean(['v0.1.3']) }),
      '0.1.4'
    );
  });

  test('the placeholder is not a release: the single tag on HEAD is', () => {
    assert.equal(
      resolveClientVersion({ packageVersion: PLACEHOLDER, git: clean(['v0.1.3']) }),
      '0.1.3'
    );
  });

  test('two release tags on HEAD is refused, never guessed', () => {
    assert.throws(
      () => resolveClientVersion({ packageVersion: PLACEHOLDER, git: clean(['v0.1.1', 'v0.1.2']) }),
      /several release tags \(0\.1\.1, 0\.1\.2\)/
    );
  });

  test('a tag that only looks like a release is ignored', () => {
    assert.equal(
      resolveClientVersion({
        packageVersion: PLACEHOLDER,
        git: clean(['v0.1.3x', 'v0.1.0', 'v0.1.01']),
      }),
      DEV_VERSION
    );
  });

  test('tracked changes on a tag are not the release', () => {
    assert.equal(
      resolveClientVersion({ packageVersion: PLACEHOLDER, git: { tags: ['v0.1.3'], dirty: true } }),
      DEV_VERSION
    );
  });

  test('no repository and no stamp is a dev build', () => {
    assert.equal(resolveClientVersion({ packageVersion: PLACEHOLDER, git: null }), DEV_VERSION);
  });

  test('a malformed explicit or stamped version is refused', () => {
    assert.throws(() =>
      resolveClientVersion({ env: 'latest', packageVersion: PLACEHOLDER, git: null })
    );
    assert.throws(() => resolveClientVersion({ packageVersion: '1.0.0', git: null }));
  });
});

describe('an explicit value is checked against the tag', () => {
  test('a mistyped SC_CLIENT_VERSION contradicting the one tag on HEAD is refused', () => {
    assert.throws(
      () =>
        resolveClientVersion({ env: '0.1.2', packageVersion: PLACEHOLDER, git: clean(['v0.1.3']) }),
      /HEAD is tagged v0\.1\.3/
    );
    assert.equal(
      resolveClientVersion({ env: '0.1.3', packageVersion: PLACEHOLDER, git: clean(['v0.1.3']) }),
      '0.1.3'
    );
  });
});

// gates.sh records a gate on exit 0, so the wrapper must never turn a failure into 0.
describe('execWithVersion: the exit status', () => {
  test("passes the version and the child's exit code through", () => {
    assert.equal(
      execWithVersion('0.1.5', 'sh', ['-c', 'test "$SC_CLIENT_VERSION" = 0.1.5 && exit 3']),
      3
    );
    assert.equal(execWithVersion('0.1.5', 'sh', ['-c', 'exit 0']), 0);
  });

  test('a child killed by a signal is a failure (128 + signal), not 0', () => {
    assert.equal(execWithVersion('0.1.5', 'sh', ['-c', 'kill -9 $$']), 137);
  });

  test('a command that cannot start is a failure, not 0', () => {
    assert.equal(execWithVersion('0.1.5', 'no-such-binary-251', []), 127);
  });
});

describe('the CLI entry point', () => {
  // gates.sh records exit 0 as a pass: started through a symlink, the CLI must still run.
  test('started through a symlinked path, --exec still runs and fails with the child', () => {
    const dir = mkdtempSync(join(tmpdir(), 'client-version-link-'));
    try {
      const here = fileURLToPath(new URL('.', import.meta.url));
      symlinkSync(here, join(dir, 'link'));
      const r = spawnSync(
        process.execPath,
        [join(dir, 'link', 'client-version.mjs'), '--exec', 'false'],
        {
          encoding: 'utf8',
        }
      );
      assert.equal(r.status, 1, r.stderr);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});

describe('assertClientVersion', () => {
  test('accepts a release and the dev value only', () => {
    assert.equal(assertClientVersion('0.1.12'), '0.1.12');
    assert.equal(assertClientVersion(DEV_VERSION), DEV_VERSION);
    for (const bad of ['', '0.1.0', '0.1.01', '0.2.1', 'v0.1.1', undefined]) {
      assert.throws(() => assertClientVersion(bad), /neither a release/, String(bad));
    }
  });
});

describe('rule 3 against a real repository', () => {
  function sh(cwd, ...args) {
    const r = spawnSync('git', args, { cwd, encoding: 'utf8' });
    assert.equal(r.status, 0, `git ${args.join(' ')}: ${r.stderr}`);
    return r.stdout;
  }

  /** A repo shaped like this one where it matters: a connection package.json at the placeholder. */
  function repo() {
    const dir = mkdtempSync(join(tmpdir(), 'client-version-'));
    const main = join(dir, 'main');
    mkdirSync(join(main, 'client/packages/connection'), { recursive: true });
    writeFileSync(
      join(main, 'client/packages/connection/package.json'),
      JSON.stringify({ name: '@soliscode/connection', version: PLACEHOLDER })
    );
    sh(dir, 'init', '-q', main);
    sh(main, '-c', 'user.email=t@example.invalid', '-c', 'user.name=t', 'add', '.');
    sh(main, '-c', 'user.email=t@example.invalid', '-c', 'user.name=t', 'commit', '-q', '-m', 'c');
    return { dir, main };
  }

  function tag(cwd, name) {
    sh(
      cwd,
      '-c',
      'user.email=t@example.invalid',
      '-c',
      'user.name=t',
      'tag',
      '-a',
      name,
      '-m',
      name
    );
  }

  test('a worktree made from an annotated tag reports that tag', () => {
    const { dir, main } = repo();
    try {
      tag(main, 'v0.1.1');
      sh(main, 'worktree', 'add', '-q', '--detach', join(dir, 'wt'), 'v0.1.1');
      assert.equal(clientVersion(join(dir, 'wt'), undefined), '0.1.1');
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  // The case `describe --exact-match` gets wrong: it prints v0.1.2 here.
  test('two tags on the checked-out commit is refused, not reported as the newest', () => {
    const { dir, main } = repo();
    try {
      tag(main, 'v0.1.1');
      tag(main, 'v0.1.2');
      sh(main, 'worktree', 'add', '-q', '--detach', join(dir, 'wt'), 'v0.1.1');
      assert.throws(() => clientVersion(join(dir, 'wt'), undefined), /several release tags/);
      assert.equal(
        clientVersion(join(dir, 'wt'), '0.1.1'),
        '0.1.1',
        'the explicit value resolves it'
      );
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  test('a modified checkout on the tag is a dev build', () => {
    const { dir, main } = repo();
    try {
      tag(main, 'v0.1.1');
      writeFileSync(
        join(main, 'client/packages/connection/package.json'),
        '{"name":"x","version":"0.1.0"} '
      );
      assert.equal(readGit(main)?.dirty, true);
      assert.equal(clientVersion(main, undefined), DEV_VERSION);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  test('an untagged commit is a dev build; outside any repository too', () => {
    const { dir, main } = repo();
    try {
      assert.equal(clientVersion(main, undefined), DEV_VERSION);
      const bare = mkdtempSync(join(tmpdir(), 'client-version-nogit-'));
      mkdirSync(join(bare, 'client/packages/connection'), { recursive: true });
      writeFileSync(
        join(bare, 'client/packages/connection/package.json'),
        JSON.stringify({ version: PLACEHOLDER })
      );
      try {
        assert.equal(readGit(bare), null);
        assert.equal(clientVersion(bare, undefined), DEV_VERSION);
      } finally {
        rmSync(bare, { recursive: true, force: true });
      }
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
