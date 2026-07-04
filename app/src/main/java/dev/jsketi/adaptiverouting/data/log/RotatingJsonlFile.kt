package dev.jsketi.adaptiverouting.data.log

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/**
 * 회전(rotation) JSONL 파일 라이터 (지침 §1 회전 요구).
 *
 * - `<dir>/diag-<idx>.jsonl` (idx = 0..[maxFiles]-1) 순환.
 * - 현재 파일이 [maxBytes] 초과하면 다음 인덱스로 회전. 최대 [maxFiles] 개(총 ~maxBytes*maxFiles).
 * - **시작 시 이어쓰기**: dir 내 가장 최근 수정된 diag-*.jsonl 을 현재 파일로 채택(없으면 idx 0 신규).
 * - 회전 시 다음 인덱스 파일을 **덮어쓴다**(가장 오래된 것부터 재사용 → 링버퍼 효과, 총량 상한 유지).
 *
 * ## 스레드 (지침 §1 성능 가드)
 * 이 클래스는 스레드 안전하지 않다. [DiagLogger] 전용 단일 스레드에서만 호출된다(직렬화 보장).
 * [BufferedWriter] 로 감싸 syscall 을 모으고, flush 는 호출부가 주기·ERROR 시에 명시적으로 한다.
 *
 * @param dir       로그 디렉터리(`filesDir/diag`). 없으면 생성.
 * @param maxBytes  파일당 상한(기본 5MB).
 * @param maxFiles  최대 파일 수(기본 6 → 총 ~30MB).
 * @param baseName  파일 접두(기본 "diag").
 */
internal class RotatingJsonlFile(
    private val dir: File,
    private val maxBytes: Long = 5L * 1024 * 1024,
    private val maxFiles: Int = 6,
    private val baseName: String = "diag",
) {
    private var index: Int = 0
    private var currentFile: File
    private var writer: BufferedWriter
    private var currentBytes: Long = 0

    init {
        if (!dir.exists()) dir.mkdirs()
        // 이어쓰기: 가장 최근 수정된 diag-*.jsonl 채택. 그 파일이 상한 미만이면 이어쓰고, 초과면 다음으로 회전.
        val existing = listLogFiles()
        val latest = existing.maxByOrNull { it.lastModified() }
        if (latest != null) {
            index = indexOf(latest) ?: 0
            currentFile = latest
            currentBytes = latest.length()
        } else {
            index = 0
            currentFile = fileFor(0)
        }
        writer = BufferedWriter(FileWriter(currentFile, /* append = */ true))
        // 채택 파일이 이미 상한 초과면 즉시 회전(다음 write 가 비대 파일에 붙지 않게).
        if (currentBytes >= maxBytes) rotate()
    }

    /** 한 줄(개행 포함) 기록. 필요 시 회전. 바이트 카운트는 UTF-8 근사(문자 수 + 개행)로 갱신. */
    fun writeLine(line: String) {
        writer.write(line)
        writer.write("\n")
        // UTF-8 정확 바이트 대신 근사(대부분 ASCII, 한글 사유는 소수) — 회전 판정에 충분.
        // 정확성이 필요하면 line.toByteArray(Charsets.UTF_8).size 를 쓸 수 있으나 핫패스 할당을 피한다.
        currentBytes += line.length.toLong() + 1
        if (currentBytes >= maxBytes) rotate()
    }

    fun flush() {
        writer.flush()
    }

    fun close() {
        runCatching { writer.flush() }
        runCatching { writer.close() }
    }

    /** 현재까지 기록된 모든 로그 파일(최신 수정 순 아님 — 인덱스 순). 내보내기·크기 집계용. */
    fun logFiles(): List<File> = listLogFiles().sortedBy { indexOf(it) ?: Int.MAX_VALUE }

    /** 전체 로그 총 바이트(UI 사용량 표시용). */
    fun totalBytes(): Long = listLogFiles().sumOf { it.length() }

    /** 다음 인덱스로 회전(모듈로 [maxFiles]). 대상 파일을 비우고(가장 오래된 재사용) 새 writer 개시. */
    private fun rotate() {
        runCatching { writer.flush() }
        runCatching { writer.close() }
        index = (index + 1) % maxFiles
        currentFile = fileFor(index)
        // 링버퍼: 재사용 인덱스의 기존 내용 파기(append=false 로 truncate).
        writer = BufferedWriter(FileWriter(currentFile, /* append = */ false))
        currentBytes = 0
    }

    private fun fileFor(i: Int): File = File(dir, "$baseName-$i.jsonl")

    private fun listLogFiles(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.startsWith("$baseName-") && f.name.endsWith(".jsonl") }
            ?.toList().orEmpty()

    private fun indexOf(f: File): Int? =
        f.name.removePrefix("$baseName-").removeSuffix(".jsonl").toIntOrNull()

    // 테스트 가시성: 현재 활성 파일/인덱스 확인용.
    internal fun currentIndexForTest(): Int = index
    internal fun currentFileForTest(): File = currentFile
}
