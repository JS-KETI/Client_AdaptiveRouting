package dev.jsketi.adaptiverouting.data.root

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 테스트용 페이크 RootShell (지침 §4 — "페이크 RootShell", RootShell 추상화 분리).
 *
 * 실제 su 세션 없이 명령별 응답을 스크립팅한다:
 *  - [responder] 로 명령→[ShellResult] 를 매핑(정규식·부분일치 등 테스트가 자유 구성).
 *  - [executed] 에 실행된 명령을 **순서대로** 기록 → apply/reconcile 명령 순서·롤백 순서 검증(지침 §4).
 *  - [available] StateFlow 토글로 root 없음(F6) 시나리오.
 *
 * 기본 responder 는 모든 명령 성공(RC=0, stdout="").
 */
class FakeRootShell(
    initialAvailable: Boolean = true,
    private val responder: (String) -> ShellResult = { ShellResult("", 0) },
) : RootShell {

    private val _available = MutableStateFlow(initialAvailable)
    override val available: StateFlow<Boolean> = _available.asStateFlow()

    /** 실행된 명령 기록(순서 보존). 테스트가 시퀀스 검증에 사용. */
    val executed: MutableList<String> = mutableListOf()

    fun setAvailable(v: Boolean) { _available.value = v }

    override suspend fun exec(cmd: String, timeoutMs: Long): ShellResult {
        executed += cmd
        if (!_available.value) return ShellResult("", -1, sessionError = true)
        return responder(cmd)
    }

    override fun close() { _available.value = false }
}
