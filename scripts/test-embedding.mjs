// Based on Stream29/Kodex utils/kauri/scripts at 282990bc3b4e50d351da64a7674c9bf9e279fbd1.
import {test} from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync, mkdirSync, writeFileSync, readFileSync, symlinkSync, rmSync} from 'node:fs';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {execFileSync, spawnSync} from 'node:child_process';

const script = fileURLToPath(new URL('./embed-frontend.mjs', import.meta.url));
const fixturePrefix = fileURLToPath(new URL('../.embedding-test-', import.meta.url));
function fixture(run) {
    const directory = mkdtempSync(fixturePrefix);
    try {
        const input = join(directory, 'frontend');
        const output = join(directory, 'frontend.pack');
        mkdirSync(input);
        const pack = () => execFileSync(process.execPath, [script, 'pack', input, output], {stdio: 'pipe'});
        run({input, output, pack, directory});
    } finally {
        rmSync(directory, {recursive: true, force: true});
    }
}

test('archive layout, deterministic ordering and source-map exclusion', () => fixture(({input, output, pack}) => {
    mkdirSync(join(input, 'reader'));
    writeFileSync(join(input, 'z.wasm'), Buffer.from([0, 1, 255]));
    writeFileSync(join(input, 'reader', 'index.html'), 'reader');
    writeFileSync(join(input, 'reader', 'reader.js.map'), 'not shipped');
    writeFileSync(join(input, 'index.html'), '<html>');
    pack();
    const archive = readFileSync(output);
    assert.equal(archive.readUInt32BE(0), 0x4b415552);
    assert.equal(archive.readUInt32BE(4), 3);
    let cursor = 8;
    const entries = [];
    for (let i = 0; i < 3; i++) {
        const nameLength = archive.readUInt32BE(cursor);
        const size = archive.readUInt32BE(cursor + 4);
        cursor += 8;
        const name = archive.subarray(cursor, cursor + nameLength).toString();
        cursor += nameLength;
        entries.push([name, archive.subarray(cursor, cursor + size)]);
        cursor += size;
    }
    assert.deepEqual(entries, [
        ['index.html', Buffer.from('<html>')],
        ['reader/index.html', Buffer.from('reader')],
        ['z.wasm', Buffer.from([0, 1, 255])],
    ]);
    assert.equal(cursor, archive.length);
    pack();
    assert.deepEqual(readFileSync(output), archive);
    writeFileSync(join(input, 'index.html'), 'changed');
    pack();
    assert.notDeepEqual(readFileSync(output), archive);
}));

const failsWith = pattern => error => {
    assert.equal(error.status, 1);
    assert.match(error.stderr.toString(), pattern);
    return true;
};

test('missing index is rejected', () => fixture(({pack}) => {
    assert.throws(pack, failsWith(/Missing index\.html/));
}));
test('symlinks are rejected', () => fixture(({input, pack, directory}) => {
    writeFileSync(join(input, 'index.html'), 'index');
    writeFileSync(join(directory, 'private'), 'not shipped');
    symlinkSync(join(directory, 'private'), join(input, 'linked'));
    assert.throws(pack, failsWith(/Symlink in frontend/));
}));
test('unsupported path is rejected', () => fixture(({input, pack}) => {
    writeFileSync(join(input, 'index.html'), 'index');
    writeFileSync(join(input, 'space name'), 'invalid');
    assert.throws(pack, failsWith(/Unsupported asset path/));
}));

test('embed produces a Linux object with the archive and Kauri symbols', t => fixture(({input, output, pack, directory}) => {
    writeFileSync(join(input, 'index.html'), '<html>');
    pack();
    const object = join(directory, 'frontend.o');
    const result = spawnSync(process.execPath, [script, 'embed', output, object, 'linuxX64'], {encoding: 'utf8'});
    if (result.error) throw result.error;
    if (result.status === 1 && result.stderr.includes('Error: Clang not found in PATH or Konan')) {
        t.skip('Clang is not installed');
        return;
    }
    assert.equal(result.status, 0, result.stderr);
    const bytes = readFileSync(object);
    assert.deepEqual(bytes.subarray(0, 4), Buffer.from([0x7f, 0x45, 0x4c, 0x46]));
    assert.equal(bytes.readUInt16LE(16), 1, 'ELF relocatable object');
    assert.equal(bytes.readUInt16LE(18), 62, 'ELF x86-64');
    assert.ok(bytes.includes(readFileSync(output)), 'contains the packed archive');
    for (const symbol of ['kauri_assets_start', 'kauri_assets_end']) {
        assert.ok(bytes.includes(symbol), `contains ${symbol}`);
    }
}));
