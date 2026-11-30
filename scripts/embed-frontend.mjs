// Based on Stream29/Kodex utils/kauri/scripts at 282990bc3b4e50d351da64a7674c9bf9e279fbd1.
import {execFileSync} from 'node:child_process';
import {
    accessSync, constants, existsSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, readdirSync,
    renameSync, rmSync, statSync, writeFileSync,
} from 'node:fs';
import {homedir} from 'node:os';
import {delimiter, dirname, join, relative, resolve, sep} from 'node:path';

const triples = {
    macosArm64: 'arm64-apple-macos12',
    mingwX64: 'x86_64-w64-windows-gnu',
    linuxX64: 'x86_64-unknown-linux-gnu',
    linuxArm64: 'aarch64-unknown-linux-gnu',
};

function publish(output, write) {
    const destination = resolve(output);
    const parent = dirname(destination);
    mkdirSync(parent, {recursive: true});
    const staging = mkdtempSync(join(parent, '.embedding-'));
    try {
        const artifact = join(staging, 'artifact');
        write(artifact, staging);
        renameSync(artifact, destination);
    } finally {
        rmSync(staging, {recursive: true, force: true});
    }
}

function pack(input, output) {
    const root = resolve(input);
    if (lstatSync(root).isSymbolicLink()) throw Error(`Symlink frontend root: ${root}`);
    const files = [];
    function visit(directory) {
        for (const name of readdirSync(directory).sort()) {
            const path = join(directory, name);
            const stat = lstatSync(path);
            if (stat.isSymbolicLink()) throw Error(`Symlink in frontend: ${path}`);
            if (stat.isDirectory()) visit(path);
            else if (stat.isFile() && !name.endsWith('.map')) files.push(path);
        }
    }
    visit(root);
    if (!files.includes(join(root, 'index.html'))) throw Error('Missing index.html');
    const integer = n => {
        const bytes = Buffer.alloc(4);
        bytes.writeUInt32BE(n);
        return bytes;
    };
    const parts = [integer(0x4b415552), integer(files.length)];
    let archiveSize = 8;
    for (const path of files) {
        const name = relative(root, path).split(sep).join('/');
        if (!name.split('/').every(part => /^[A-Za-z0-9_@.-]+$/.test(part) && part !== '.' && part !== '..')) {
            throw Error(`Unsupported asset path: ${name}`);
        }
        const key = Buffer.from(name);
        const bytes = readFileSync(path);
        archiveSize += 8 + key.length + bytes.length;
        if (archiveSize > 0x7fffffff) throw Error('Embedded archive exceeds 2 GiB');
        parts.push(integer(key.length), integer(bytes.length), key, bytes);
    }
    publish(output, artifact => writeFileSync(artifact, Buffer.concat(parts, archiveSize)));
}

function isExecutableFile(path) {
    try {
        if (!statSync(path).isFile()) return false;
        accessSync(path, constants.X_OK);
        return true;
    } catch {
        return false;
    }
}

function findClang() {
    const executable = process.platform === 'win32' ? 'clang.exe' : 'clang';
    for (const dir of (process.env.PATH ?? '').split(delimiter).filter(Boolean)) {
        const path = resolve(dir, executable);
        if (isExecutableFile(path)) return path;
    }
    const dependencies = join(process.env.KONAN_DATA_DIR || join(homedir(), '.konan'), 'dependencies');
    if (existsSync(dependencies)) {
        const llvmDirs = readdirSync(dependencies)
            .filter(name => name.startsWith('llvm-'))
            .sort((a, b) => b.localeCompare(a, 'en', {numeric: true}));
        for (const llvm of llvmDirs) {
            const path = join(dependencies, llvm, 'bin', executable);
            if (isExecutableFile(path)) return path;
        }
    }
    throw Error('Clang not found in PATH or Konan LLVM dependencies; pass the compiler as the last argument.');
}

function embed(input, output, target, compiler) {
    if (!Object.hasOwn(triples, target)) throw Error(`Unknown target: ${target}`);
    const clang = compiler || findClang();
    const apple = target === 'macosArm64';
    const prefix = apple ? '_' : '';
    const section = apple ? '.section __TEXT,__kauri,regular,no_dead_strip'
        : target === 'mingwX64' ? '.section .rdata,"dr"' : '.section .rodata.kauri,"a"';
    publish(output, (artifact, staging) => {
        const source = join(staging, 'assets.s');
        writeFileSync(source, `${section}
.p2align 3
.globl ${prefix}kauri_assets_start
${prefix}kauri_assets_start:
.incbin ${JSON.stringify(resolve(input))}
.globl ${prefix}kauri_assets_end
${prefix}kauri_assets_end:
${target.startsWith('linux') ? '.section .note.GNU-stack,"",@progbits' : ''}
`);
        execFileSync(clang, [`--target=${triples[target]}`, '-c', source, '-o', artifact], {stdio: 'inherit'});
    });
}

const [operation, input, output, target, compiler] = process.argv.slice(2);
if (!input || !output || (operation !== 'pack' && operation !== 'embed')) {
    throw Error('Usage: embed-frontend.mjs pack <dist-dir> <archive> | embed <archive> <object> <target> [clang]');
}
if (operation === 'pack') pack(input, output);
else embed(input, output, target, compiler);
