package dev.jsketi.adaptiverouting.data.log

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 진단 로그 내보내기·관리 (지침 §3).
 *
 * - [exportZip]: `cacheDir/export` 에 zip 생성(diag 로그 + logcat 덤프 + 기기·앱 정보) → FileProvider
 *   공유 Intent 반환. zip 전 [DiagLogger.flushBlocking] 로 버퍼를 파일에 반영(호출부 책임 — 여기서도 방어적 호출).
 * - [exportCsv]: SAMPLE 로그를 재생 하니스 CSV(A §10 / B §12.2 스키마)로 변환 → 공유 Intent 반환.
 * - [clearLogs]: diag 디렉터리의 로그 파일 삭제(UI 확인 다이얼로그 후 호출).
 * - [currentSizeBytes] / [humanSize]: 사용량 표시.
 *
 * FileProvider authority = `${applicationId}.fileprovider`(Manifest 선언). cache-path 로 공유.
 *
 * 스레드: I/O 를 수행하므로 호출부가 백그라운드(Dispatchers.IO)에서 실행해야 한다.
 */
object LogExporter {

    private const val TAG = "LogExporter"
    private const val AUTHORITY_SUFFIX = ".fileprovider"
    private const val EXPORT_SUBDIR = "export"    // cacheDir/export (FileProvider cache-path 노출)

    /** diag 로그 디렉터리(`filesDir/diag`). [DiagLogger] 와 동일 경로 규약. */
    fun diagDir(context: Context): File = File(context.filesDir, "diag")

    /** 현재 로그 총 바이트. */
    fun currentSizeBytes(context: Context): Long = RotatingJsonlFileSize.totalBytes(diagDir(context))

    /** 사람이 읽는 크기 문자열(예: "1.4 MB"). */
    fun humanSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
        bytes >= 1024L -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    /**
     * 진단 zip 생성 + 공유 Intent(ACTION_SEND).
     *
     * zip 내용물:
     *  - `diag/diag-*.jsonl` (구조화 이벤트 로그)
     *  - `logcat.txt` (`logcat -d -v time` — 현 프로세스 필터)
     *  - `device_info.txt` (앱 버전·모델·SDK 등)
     *
     * @param logger flush 를 위한 로거(null 이면 flush 생략 — 이미 flush 된 상태 가정).
     * @return 공유 Intent(호출부가 chooser 로 startActivity). 실패 시 null.
     */
    fun exportZip(context: Context, logger: DiagLogger?): Intent? {
        logger?.flushBlocking()
        val exportDir = File(context.cacheDir, EXPORT_SUBDIR).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        val zipFile = File(exportDir, "diag_$stamp.zip")

        val ok = runCatching {
            ZipOutputStream(zipFile.outputStream().buffered()).use { zos ->
                // 1) 구조화 로그 파일들.
                val logs = RotatingJsonlFileSize.logFiles(diagDir(context))
                for (f in logs) addFileEntry(zos, "diag/${f.name}", f)
                // 2) logcat 덤프(현 프로세스 필터).
                addStringEntry(zos, "logcat.txt", dumpLogcat())
                // 3) 기기·앱 정보.
                addStringEntry(zos, "device_info.txt", deviceInfo(context))
            }
        }.onFailure { Log.w(TAG, "zip 생성 실패: ${it.message}") }.isSuccess

        if (!ok) return null
        return shareIntent(context, zipFile, "application/zip")
    }

    /**
     * SAMPLE 로그 → CSV(재생 하니스 입력) 파일 생성 + 공유 Intent.
     * @return 공유 Intent. 실패 시 null.
     */
    fun exportCsv(context: Context, logger: DiagLogger?): Intent? {
        logger?.flushBlocking()
        val exportDir = File(context.cacheDir, EXPORT_SUBDIR).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        val csvFile = File(exportDir, "samples_$stamp.csv")

        val ok = runCatching {
            csvFile.bufferedWriter().use { w ->
                w.write(SampleSchema.CSV_HEADER)
                w.write("\n")
                // 로그 파일들을 인덱스 순으로 순회하며 SAMPLE 라인만 변환(스트리밍).
                for (f in RotatingJsonlFileSize.logFiles(diagDir(context))) {
                    f.bufferedReader().useLines { seq ->
                        for (line in seq) {
                            val row = SampleCsvConverter.convertLine(line) ?: continue
                            w.write(row)
                            w.write("\n")
                        }
                    }
                }
            }
        }.onFailure { Log.w(TAG, "CSV 생성 실패: ${it.message}") }.isSuccess

        if (!ok) return null
        return shareIntent(context, csvFile, "text/csv")
    }

    /** 로그 파일 전체 삭제(관리 UI "로그 지우기"). @return 삭제된 파일 수. */
    fun clearLogs(context: Context): Int {
        val logs = RotatingJsonlFileSize.logFiles(diagDir(context))
        var n = 0
        for (f in logs) if (runCatching { f.delete() }.getOrDefault(false)) n++
        Log.i(TAG, "로그 지움 — $n 개 파일 삭제")
        return n
    }

    // ────────────────────────── 내부 ──────────────────────────

    private fun shareIntent(context: Context, file: File, mime: String): Intent {
        val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, file)
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "적응형 라우팅 진단 로그 — ${file.name}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun addFileEntry(zos: ZipOutputStream, entryName: String, file: File) {
        if (!file.exists()) return
        zos.putNextEntry(ZipEntry(entryName))
        FileInputStream(file).use { it.copyTo(zos) }
        zos.closeEntry()
    }

    private fun addStringEntry(zos: ZipOutputStream, entryName: String, content: String) {
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    /**
     * 현 프로세스 logcat 덤프(`logcat -d -v time --pid=<pid>`). 실패해도 빈 문자열(내보내기는 계속).
     * 앱 프로세스 로그만 필터해 타사 앱 로그 노출을 피한다.
     */
    private fun dumpLogcat(): String = runCatching {
        val pid = android.os.Process.myPid()
        val proc = ProcessBuilder(
            listOf("logcat", "-d", "-v", "time", "--pid=$pid"),
        ).redirectErrorStream(true).start()
        val out = StringBuilder()
        BufferedReader(InputStreamReader(proc.inputStream)).use { r ->
            var line: String?
            while (r.readLine().also { line = it } != null) {
                out.append(line).append('\n')
            }
        }
        runCatching { proc.waitFor() }
        out.toString()
    }.getOrElse { "logcat 덤프 실패: ${it.message}\n(일부 기기·정책에서 --pid 필터 미지원 가능)" }

    /** 기기·앱 정보 텍스트(버전·모델·SDK 등). */
    private fun deviceInfo(context: Context): String {
        val pkg = runCatching {
            val pm = context.packageManager
            val info = pm.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
            "${info.versionName} ($code)"
        }.getOrDefault("n/a")
        return buildString {
            appendLine("=== 적응형 라우팅 진단 정보 ===")
            appendLine("생성 시각: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())}")
            appendLine("앱 패키지: ${context.packageName}")
            appendLine("앱 버전: $pkg")
            appendLine("--- 기기 ---")
            appendLine("제조사: ${Build.MANUFACTURER}")
            appendLine("모델: ${Build.MODEL}")
            appendLine("기기: ${Build.DEVICE}")
            appendLine("제품: ${Build.PRODUCT}")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("빌드: ${Build.DISPLAY}")
            appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        }
    }
}
