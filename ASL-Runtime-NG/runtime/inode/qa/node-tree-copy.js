// Linux 普通用户运行 node node-tree-copy.js。用严格 umask 触发复制后的权限恢复，
// 同时核对 libuv 的 scandir 与逐项读取目录看到的托管普通文件和真实软链接。
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const { tmpdir } = require('node:os');
const { join } = require('node:path');

const data = '{"name":"plain"}\n';
const uid = process.geteuid();

function kind(entry) {
    if (entry.isFile()) return 'file';
    if (entry.isDirectory()) return 'directory';
    if (entry.isSymbolicLink()) return 'link';
    return 'other';
}

async function checkFile(path, mode) {
    const info = await fs.lstat(path);
    assert.equal(kind(info), 'file', path);
    assert.equal(info.uid, uid, path);
    assert.equal(info.mode & 0o7777, mode, path);
    assert.equal(await fs.readFile(path, 'utf8'), data, path);
}

async function checkTree(root, mode) {
    const dir = join(root, 'nested', '.hidden');
    const listed = await fs.readdir(dir, { withFileTypes: true });
    const iterated = [];
    for await (const entry of await fs.opendir(dir)) iterated.push(entry);
    for (const [method, entries] of [['readdir', listed], ['opendir', iterated]]) {
        assert.deepEqual(entries.map(e => e.name).sort(), ['alias', 'info.json'], method);
        for (const entry of entries) {
            const path = join(dir, entry.name);
            assert.equal(kind(entry), kind(await fs.lstat(path)), method + ' ' + path);
        }
    }
    await checkFile(join(dir, 'info.json'), mode);
    const alias = join(dir, 'alias');
    assert.equal(kind(await fs.lstat(alias)), 'link', alias);
    assert.equal(await fs.readlink(alias), 'info.json', alias);
    assert.equal(await fs.readFile(alias, 'utf8'), data, alias);
}

async function main() {
    assert.notEqual(uid, 0, '请使用普通用户运行');
    const work = await fs.mkdtemp(join(tmpdir(), 'ng-tree-copy-'));
    const old = process.umask(0o077);
    try {
        for (const mode of [0o600, 0o644, 0o700, 0o755]) {
            const tag = mode.toString(8);
            const src = join(work, 'src-' + tag);
            const dst = join(work, 'dst-' + tag);
            const single = join(work, 'file-' + tag);
            const dir = join(src, 'nested', '.hidden');
            const file = join(dir, 'info.json');
            await fs.mkdir(dir, { recursive: true });
            await fs.writeFile(file, data, { flag: 'wx' });
            await fs.chmod(file, mode);
            await fs.symlink('info.json', join(dir, 'alias'));
            await checkTree(src, mode);
            await fs.copyFile(file, single);
            await checkFile(single, mode);
            await fs.cp(src, dst, { recursive: true, verbatimSymlinks: true });
            await checkTree(dst, mode);
        }
    } finally {
        process.umask(old);
        await fs.rm(work, { recursive: true, force: true });
    }
    console.log('PASS readdir, opendir, lstat, symlinks, copyFile and cp modes');
}

main().catch(error => {
    console.error(error);
    process.exitCode = 1;
});
