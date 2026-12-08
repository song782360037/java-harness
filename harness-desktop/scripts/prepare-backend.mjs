// 准备桌面打包所需的后端资源：构建（或复用）后端 JAR、按当前平台依赖裁剪内置 JRE、生成跨平台应用图标。
// 需要 JAVA_HOME 指向 JDK 21+（使用其中的 jar、jdeps、jlink）。
// 可选参数：--jar <path> 直接复用已构建验证好的 harness-server JAR（CI 多平台打包避免重复编译）。
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { writeIcons } from './icon.mjs'

const desktop = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const root = path.resolve(desktop, '..')
const web = path.join(root, 'harness-web')
const output = path.join(desktop, 'build', 'backend')
const windows = process.platform === 'win32'

export const REACTOR_MODULES = Object.freeze([
  'harness-spi',
  'harness-core',
  'harness-adapters',
  'harness-server',
])

const STALE_COMPILE_SUBDIRS = Object.freeze(['classes', 'maven-status', 'generated-sources'])

/** 清理各 Maven 模块残留的编译产物，防止 IDE 增量编译器（如 JDT）写入的损坏 .class 被跳过重编译。 */
export function cleanReactorClasses(repoRoot, modules = REACTOR_MODULES) {
  const removed = []
  for (const mod of modules) {
    for (const subdir of STALE_COMPILE_SUBDIRS) {
      const dir = path.join(repoRoot, mod, 'target', subdir)
      if (fs.existsSync(dir)) {
        fs.rmSync(dir, { recursive: true, force: true })
        removed.push(dir)
      }
    }
  }
  return removed
}

/** 构造桌面后端打包参数：带 clean 且容忍 Windows 上无关锁定目录，确保从干净源码重新编译打包。 */
export function mavenPackageArgs() {
  return ['-q', '-Pweb', '-pl', 'harness-server', '-am', '-DskipTests', '-Dmaven.clean.failOnError=false', 'clean', 'package']
}

/** 用临时目录原子替换目标目录；Windows 上目标被运行中进程占用时抛出明确提示且不破坏原目录。 */
export function replaceDirectoryAtomically(stagingDir, targetDir, fsApi = fs) {
  const backupDir = `${targetDir}.old`
  fsApi.rmSync(backupDir, { recursive: true, force: true })
  const existed = fsApi.existsSync(targetDir)
  if (existed) {
    try {
      fsApi.renameSync(targetDir, backupDir)
    } catch (error) {
      if (error?.code === 'EPERM' || error?.code === 'EBUSY') {
        const locked = new Error(`无法更新 ${targetDir}：文件正在被占用，请先完全退出运行中的 Java Harness 桌面端（包括系统托盘）后重试`)
        locked.code = error.code
        throw locked
      }
      throw error
    }
  }
  try {
    fsApi.renameSync(stagingDir, targetDir)
  } catch (error) {
    if (existed && fsApi.existsSync(backupDir) && !fsApi.existsSync(targetDir)) {
      try { fsApi.renameSync(backupDir, targetDir) } catch { /* 保留备份目录便于排查。 */ }
    }
    throw error
  }
  if (existed) {
    fsApi.rmSync(backupDir, { recursive: true, force: true })
  }
}

/** jdeps 无法发现的运行期模块：TLS 椭圆曲线、平台证书库、PKCS#11、中文区域数据、字符集、ZIP 文件系统、DNS 解析与内置 HTTP 服务。 */
export function extraModules(platform = process.platform) {
  return [
    'jdk.crypto.ec',
    ...(platform === 'win32' ? ['jdk.crypto.mscapi'] : []),
    'jdk.crypto.cryptoki',
    'jdk.localedata',
    'jdk.charsets',
    'jdk.zipfs',
    'jdk.naming.dns',
    'jdk.httpserver',
  ]
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main()
}

function main() {
  const jdk = process.env.JAVA_HOME
  const tool = (name) => path.join(jdk, 'bin', windows ? `${name}.exe` : name)
  if (!jdk || !fs.existsSync(tool('jlink'))) fail('JAVA_HOME 需要指向 JDK 21 或更高版本（包含 jlink）')

  const prebuiltJar = readOption('--jar') || process.env.HARNESS_SERVER_JAR || ''
  let sourceJar
  if (prebuiltJar) {
    sourceJar = path.resolve(prebuiltJar)
    if (!fs.existsSync(sourceJar)) fail(`指定的后端 JAR 不存在：${sourceJar}`)
  } else {
    if (!fs.existsSync(path.join(web, 'node_modules'))) run('npm', ['ci'], web)
    run('npm', ['run', 'build'], web)
    cleanReactorClasses(root)
    const mvnArgs = mavenPackageArgs()
    if (windows) {
      run(path.join(root, 'mvnw.cmd'), mvnArgs, root)
    } else {
      run('sh', ['./mvnw', ...mvnArgs], root)
    }
    const target = path.join(root, 'harness-server', 'target')
    const jarName = fs.existsSync(target)
      ? fs.readdirSync(target).find((name) => /^harness-server-[\d.]+(-SNAPSHOT)?\.jar$/.test(name))
      : undefined
    if (!jarName) fail(`未在 ${target} 找到后端 JAR`)
    sourceJar = path.join(target, jarName)
  }

  const staging = path.join(desktop, 'build', '.backend-staging')
  fs.rmSync(staging, { recursive: true, force: true })
  fs.mkdirSync(staging, { recursive: true })
  try {
    const jar = path.join(staging, 'harness-server.jar')
    fs.copyFileSync(sourceJar, jar)

    const modules = [...new Set([...dependencies(jar, tool), ...extraModules()])].sort()
    console.log(`内置 JRE 模块（${process.platform}/${process.arch}）：${modules.join(',')}`)
    run(tool('jlink'), [
      '--add-modules', modules.join(','),
      '--strip-debug', '--no-man-pages', '--no-header-files', '--compress=zip-6',
      '--output', path.join(staging, 'runtime'),
    ], root)

    replaceDirectoryAtomically(staging, output)
  } catch (error) {
    fs.rmSync(staging, { recursive: true, force: true })
    fail(error instanceof Error ? error.message : String(error))
  }

  writeIcons(path.join(desktop, 'build'))

  // electron-builder 通过 electronDist 直接复用 node_modules 里的 Electron，不再重复下载；
  // 解压目录缺失时（例如安装时跳过了二进制）用 Electron 自带的安装脚本补齐，它会优先命中本机缓存。
  const electron = path.join(desktop, 'node_modules', 'electron')
  if (!fs.existsSync(path.join(electron, 'dist', 'version'))) run(process.execPath, [path.join(electron, 'install.js')], desktop)
  console.log(`后端资源已就绪：${output}`)
}

function readOption(flag) {
  const index = process.argv.indexOf(flag)
  return index >= 0 && index + 1 < process.argv.length ? process.argv[index + 1] : ''
}

/** 解压 Spring Boot JAR，用 jdeps 分析应用类与全部依赖库实际用到的 JDK 模块。 */
function dependencies(bootJar, tool) {
  const work = path.join(desktop, 'build', '.jdeps')
  fs.rmSync(work, { recursive: true, force: true })
  fs.mkdirSync(work, { recursive: true })
  try {
    run(tool('jar'), ['xf', bootJar], work)
    const libs = fs.readdirSync(path.join(work, 'BOOT-INF', 'lib'))
      .filter((name) => name.endsWith('.jar'))
      .map((name) => path.join('BOOT-INF', 'lib', name))
    const result = spawnSync(tool('jdeps'), [
      '--ignore-missing-deps', '--print-module-deps', '--multi-release', '21',
      '--class-path', libs.join(path.delimiter),
      path.join('BOOT-INF', 'classes'), ...libs,
    ], { cwd: work, encoding: 'utf8' })
    if (result.status !== 0) fail(`jdeps 分析失败：\n${result.stderr || result.stdout}`)
    const line = result.stdout.trim().split(/\r?\n/).pop()
    return line.split(',').map((name) => name.trim()).filter(Boolean)
  } finally {
    fs.rmSync(work, { recursive: true, force: true })
  }
}

function run(command, args, cwd) {
  // Windows 上 npm、mvnw 是 .cmd 脚本，需要经由 shell 启动；参数均不含空格以外的特殊字符。
  const shell = windows && !command.endsWith('.exe')
  // 不带路径的命令名不能加引号，否则 cmd 会把 npm.cmd 的 %~dp0 解析成当前目录。
  const quote = (value) => (shell && /\s/.test(value) ? `"${value}"` : value)
  const result = spawnSync(quote(command), args.map(quote), { cwd, stdio: 'inherit', shell })
  if (result.status !== 0) fail(`命令执行失败（${result.status}）：${command} ${args.join(' ')}`)
}

function fail(message) {
  console.error(message)
  process.exit(1)
}
