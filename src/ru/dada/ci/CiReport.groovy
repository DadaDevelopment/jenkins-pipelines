package ru.dada.ci

import com.cloudbees.groovy.cps.NonCPS

/**
 * What GitHub shows for one finished build: a commit-status line and a
 * check-run (title, summary, text in markdown).
 *
 * Pure formatting with no Jenkins API, so it runs headless:
 *   groovy -cp src:test/stubs test/CiReportTest.groovy
 * vars/ciReport.groovy collects the input map from the running build.
 *
 * Input map (only result is required):
 *   result         SUCCESS | UNSTABLE | FAILURE | ABORTED | NOT_BUILT
 *   project, job, buildNumber, buildUrl, branch, changeId, changeTarget,
 *   changeUrl, commit, commitAuthor, commitMessage, durationMs
 *   stages         List<Map> [name, result, durationMs] in run order
 *   failedStage    stage that was running when the build failed
 *   error          the exception text
 *   logLines       console tail, oldest first
 *   tests          [total, failed, skipped, failures: List<Map>[name, message]]
 *
 * The log excerpt is the body of the failed stage only (the lines between its
 * "[Pipeline] { (Name)" and the matching "[Pipeline] // stage"), with values
 * that look like credentials masked: a check run is readable by everyone who can
 * read the repository, which is a wider audience than Jenkins itself.
 */
class CiReport implements Serializable {

    /** GitHub rejects longer commit-status descriptions. */
    static final int STATUS_DESCRIPTION_MAX = 140
    /** GitHub caps check output summary and text at 65535 characters each. */
    static final int CHECK_FIELD_MAX = 60000
    static final int CHECK_TITLE_MAX = 200
    static final int HIGHLIGHT_LINES = 25
    static final int TAIL_LINES = 20
    /** A log line on GitHub; TypeScript repeats a whole type after the error, the start is what matters. */
    static final int LINE_MAX = 160
    static final int FAILED_TESTS_LISTED = 15
    static final int TEST_MESSAGE_MAX = 500
    /** Log tail scanned when the failed stage cannot be located. */
    static final int FALLBACK_LINES = 200
    /** Hidden marker of the one PR comment that every build of the PR rewrites. */
    static final String COMMENT_MARKER = '<!-- jenkins-report -->'
    /** GitHub rejects comment bodies over 65536 characters. */
    static final int COMMENT_MAX = 60000

    static final String ERROR_PATTERN =
            /(?i)(\berror\b|\berr!|\bfailed\b|\bfailures?\b|\bfail\b|exception|traceback|assertion|\bpanic:|\bfatal\b|✗|✖|×|exit code [1-9])/
    /** Summary lines that only say nothing failed. */
    static final String ZERO_COUNT_PATTERN = /(?i)\b0 (errors?|failed|failures?|fail)\b/
    /** Jenkins' own sh-step epilogue: already in the summary as the Jenkins error. */
    static final String STEP_EPILOGUE_PATTERN = /^(ERROR: )?script returned exit code \d+$/
    static final String TYPE_WORDS =
            'string|number|boolean|bool|str|int|float|none|null|undefined|true|false|any|unknown|object|optional|required'

    // ── log cleanup ──────────────────────────────────────────────────────────

    /** Drops the timestamper prefix, ANSI colours and hidden console notes. */
    @NonCPS
    static String cleanLine(String line) {
        if (line == null) {
            return ''
        }
        String s = line.replaceAll(/ha:\/\/\/\/[A-Za-z0-9+\/=]+/, '')
        s = s.replaceAll(/\u001B\[[0-9;]*[A-Za-z]/, '')
        s = s.replaceFirst(/^\[\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z\]\s?/, '')
        return s.replaceAll(/\s+$/, '')
    }

    /** Masks tokens, auth headers, key=value secrets and URL passwords. */
    @NonCPS
    static String redact(String line) {
        if (!line) {
            return line ?: ''
        }
        String s = line.replaceAll(
                /\b(gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|glpat-[A-Za-z0-9_-]{20,}|xox[abprs]-[A-Za-z0-9-]{10,}|eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,})/,
                '****')
        s = s.replaceAll(/(?i)(authorization:\s*(?:bearer|basic|token)\s+)\S+/, '$1****')
        s = s.replaceAll(
                /(?i)\b((?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|client[_-]?secret)["']?\s*[=:]\s*["']?)(?!(?:${TYPE_WORDS})\b)[^\s"',;)}]{4,}/,
                '$1****')
        s = s.replaceAll(/(:\/\/[^\s\/:@]+:)[^\s\/@]+@/, '$1****@')
        return s
    }

    @NonCPS
    static boolean isPipelineNoise(String line) {
        return line.trim().isEmpty() || line.startsWith('[Pipeline]')
    }

    // ── locating the failure ─────────────────────────────────────────────────

    /**
     * Lines of the last run of the named stage, cleaned. Falls back to the last
     * FALLBACK_LINES of the log when the stage marker is not in the tail.
     */
    @NonCPS
    static List<String> stageSegment(List<String> logLines, String stageName) {
        List<String> cleaned = []
        for (String raw : (logLines ?: [])) {
            cleaned.add(cleanLine(raw))
        }
        int start = -1
        if (stageName) {
            String marker = "[Pipeline] { (${stageName})".toString()
            for (int i = cleaned.size() - 1; i >= 0; i--) {
                if (cleaned[i] == marker) {
                    start = i + 1
                    break
                }
            }
        }
        if (start < 0) {
            int from = Math.max(0, cleaned.size() - FALLBACK_LINES)
            return new ArrayList<String>(cleaned.subList(from, cleaned.size()))
        }
        int depth = 0
        int end = cleaned.size()
        for (int i = start; i < cleaned.size(); i++) {
            String l = cleaned[i]
            if (l.startsWith('[Pipeline] { (')) {
                depth++
            } else if (l == '[Pipeline] // stage') {
                if (depth == 0) {
                    end = i
                    break
                }
                depth--
            }
        }
        return new ArrayList<String>(cleaned.subList(start, end))
    }

    /** Lines that name the error: compiler errors, failed tests, tracebacks. */
    @NonCPS
    static List<String> highlights(List<String> segment, int max = HIGHLIGHT_LINES) {
        List<String> out = []
        Set<String> seen = new LinkedHashSet<String>()
        for (String l : (segment ?: [])) {
            if (!isErrorLine(l)) {
                continue
            }
            String s = shorten(redact(l.trim()), LINE_MAX)
            if (seen.add(s)) {
                out.add(s)
            }
        }
        return out.size() > max ? new ArrayList<String>(out.subList(0, max)) + ["… ещё ${out.size() - max} строк с ошибками".toString()] : out
    }

    @NonCPS
    static boolean isErrorLine(String l) {
        if (isPipelineNoise(l) || l.startsWith('+ ')) {
            return false
        }
        return (l =~ ERROR_PATTERN) && !(l =~ ZERO_COUNT_PATTERN) && !(l.trim() ==~ STEP_EPILOGUE_PATTERN)
    }

    /**
     * Last lines of the stage, shell trace included: shows the command that died.
     * withoutErrors drops the error lines, which the report already lists.
     */
    @NonCPS
    static List<String> tail(List<String> segment, int max = TAIL_LINES, boolean withoutErrors = false) {
        List<String> kept = []
        for (String l : (segment ?: [])) {
            if (!isPipelineNoise(l) && !(withoutErrors && isErrorLine(l))) {
                kept.add(shorten(redact(l), LINE_MAX))
            }
        }
        int from = Math.max(0, kept.size() - max)
        return new ArrayList<String>(kept.subList(from, kept.size()))
    }

    /** "hudson.AbortException: script returned exit code 2" -> "script returned exit code 2". */
    @NonCPS
    static String errorMessage(String error) {
        String s = (error ?: '').trim()
        s = s.replaceFirst(/^(hudson\.AbortException|org\.jenkinsci\.plugins\.workflow\.steps\.FlowInterruptedException|java\.lang\.[A-Za-z]+Exception):\s*/, '')
        return redact(s.readLines() ? s.readLines()[0] : s)
    }

    // ── GitHub commit status ─────────────────────────────────────────────────

    @NonCPS
    static String statusState(String result) {
        switch (result) {
            case 'SUCCESS': return 'success'
            case 'UNSTABLE': return 'failure'
            case 'FAILURE': return 'failure'
            default: return 'error'
        }
    }

    /** One line for the PR checks list, at most 140 characters. */
    @NonCPS
    static String statusDescription(Map r) {
        String result = (r.result ?: 'FAILURE') as String
        String dur = humanDuration(r.durationMs as Long)
        Map t = r.tests as Map
        String s
        if (result == 'SUCCESS') {
            if (t) {
                int skipped = (t.skipped ?: 0) as int
                int passed = ((t.total ?: 0) as int) - ((t.failed ?: 0) as int) - skipped
                s = "✓ Тесты прошли: ${passed}${skipped ? ", пропущено ${skipped}" : ''} · ${dur}"
            } else {
                s = "✓ Сборка прошла · ${dur}"
            }
        } else if (result == 'UNSTABLE') {
            s = t ? "⚠ Упало тестов: ${t.failed} из ${t.total}${firstFailedTest(t)}" : "⚠ Сборка нестабильна · ${dur}"
        } else if (result == 'ABORTED') {
            s = "■ Остановлена${r.failedStage ? " на этапе «${r.failedStage}»" : ''} · ${dur}"
        } else {
            s = "✗ ${r.failedStage ? "${r.failedStage}: " : ''}${failureReason(r)}"
        }
        return shorten(s.toString(), STATUS_DESCRIPTION_MAX)
    }

    /** The most specific thing known about why the build failed. */
    @NonCPS
    static String failureReason(Map r) {
        Map t = r.tests as Map
        if (t && (t.failed ?: 0) > 0) {
            return "упало тестов: ${t.failed} из ${t.total}${firstFailedTest(t)}".toString()
        }
        List<String> hl = highlights(stageSegment(r.logLines as List<String>, r.failedStage as String))
        List<String> real = []
        for (String h : hl) {
            if (!h.startsWith('… ')) {
                real.add(h)
            }
        }
        if (real) {
            String first = real[0]
            return real.size() > 1 ? "${first} (+${real.size() - 1})".toString() : first
        }
        return errorMessage(r.error as String) ?: 'причина в логе Jenkins'
    }

    @NonCPS
    static String firstFailedTest(Map t) {
        List f = (t?.failures ?: []) as List
        return f ? " — ${(f[0] as Map).name}".toString() : ''
    }

    // ── GitHub check run ─────────────────────────────────────────────────────

    @NonCPS
    static String checksConclusion(String result) {
        switch (result) {
            case 'SUCCESS': return 'SUCCESS'
            case 'UNSTABLE': return 'FAILURE'
            case 'FAILURE': return 'FAILURE'
            case 'ABORTED': return 'CANCELED'
            case 'NOT_BUILT': return 'SKIPPED'
            default: return 'NEUTRAL'
        }
    }

    @NonCPS
    static String title(Map r) {
        String result = (r.result ?: 'FAILURE') as String
        String s
        switch (result) {
            case 'SUCCESS': s = "Сборка #${r.buildNumber ?: '?'} прошла"; break
            case 'UNSTABLE': s = "Сборка #${r.buildNumber ?: '?'} нестабильна: ${failureReason(r)}"; break
            case 'ABORTED': s = "Сборка #${r.buildNumber ?: '?'} остановлена"; break
            default: s = "Упала на этапе «${r.failedStage ?: '?'}»: ${failureReason(r)}"
        }
        return shorten(s.toString(), CHECK_TITLE_MAX)
    }

    /** Metadata, stages and test totals. */
    @NonCPS
    static String summary(Map r) {
        String result = (r.result ?: 'FAILURE') as String
        StringBuilder md = new StringBuilder()
        md << "### ${resultIcon(result)} ${title(r)}\n\n"
        if (result != 'SUCCESS' && r.error) {
            md << "**Ошибка Jenkins:** `${cell(errorMessage(r.error as String))}`\n\n"
        }
        md << '| | |\n|---|---|\n'
        if (r.project) {
            md << "| Проект | ${cell(r.project)} |\n"
        }
        String build = r.buildUrl ? "[${cell(r.job ?: 'build')} #${r.buildNumber}](${r.buildUrl})" : "${cell(r.job ?: '')} #${r.buildNumber ?: '?'}"
        md << "| Сборка | ${build} |\n"
        if (r.changeId) {
            String pr = r.changeUrl ? "[PR #${r.changeId}](${r.changeUrl})" : "PR #${r.changeId}"
            md << "| Изменение | ${pr}${r.changeTarget ? " → `${cell(r.changeTarget)}`" : ''} |\n"
        } else if (r.branch) {
            md << "| Ветка | `${cell(r.branch)}` |\n"
        }
        if (r.commit) {
            String c = (r.commit as String)
            String sha = c.length() > 7 ? c.substring(0, 7) : c
            String msg = r.commitMessage ? " ${cell(shorten(r.commitMessage as String, 120))}" : ''
            String who = r.commitAuthor ? " — ${cell(r.commitAuthor)}" : ''
            md << "| Коммит | `${sha}`${msg}${who} |\n"
        }
        md << "| Длительность | ${humanDuration(r.durationMs as Long)} |\n\n"

        List stages = (r.stages ?: []) as List
        if (stages) {
            md << '| Этап | Итог | Время |\n|---|---|---|\n'
            for (Object o : stages) {
                Map st = o as Map
                md << "| ${cell(st.name)} | ${resultIcon(st.result as String)} | ${humanDuration(st.durationMs as Long)} |\n"
            }
            md << '\n'
        }

        Map t = r.tests as Map
        if (t) {
            int total = (t.total ?: 0) as int
            int failed = (t.failed ?: 0) as int
            int skipped = (t.skipped ?: 0) as int
            md << "**Тесты:** всего ${total} · прошло ${total - failed - skipped} · упало ${failed} · пропущено ${skipped}\n"
        } else {
            md << '_Отчётов о тестах (JUnit XML) в этой сборке нет._\n'
        }
        return shorten(md.toString(), CHECK_FIELD_MAX)
    }

    /** Error lines and log tail of the failed stage, then the failed tests. */
    @NonCPS
    static String text(Map r) {
        StringBuilder md = new StringBuilder()
        String result = (r.result ?: 'FAILURE') as String
        if (result != 'SUCCESS') {
            List<String> segment = stageSegment(r.logLines as List<String>, r.failedStage as String)
            List<String> hl = highlights(segment)
            if (hl) {
                md << "#### Ошибки${r.failedStage ? " этапа «${r.failedStage}»" : ''}\n\n"
                md << fence(hl)
            }
            List<String> tl = tail(segment, TAIL_LINES, !hl.isEmpty())
            if (tl) {
                md << "#### Конец лога${r.failedStage ? " этапа «${r.failedStage}»" : ''}${hl ? ', без строк с ошибками' : ''}\n\n"
                md << fence(tl)
            }
        }
        Map t = r.tests as Map
        List failures = (t?.failures ?: []) as List
        if (failures) {
            md << "#### Упавшие тесты\n\n"
            for (Object o : failures) {
                Map f = o as Map
                String msg = shorten(redact(((f.message ?: '') as String).trim()), TEST_MESSAGE_MAX)
                md << "- `${cell(f.name)}`"
                if (msg) {
                    String first = msg.readLines() ? msg.readLines()[0] : msg
                    md << " — ${cell(first)}"
                }
                md << '\n'
            }
            int failed = (t.failed ?: 0) as int
            if (failed > failures.size()) {
                md << "- … и ещё ${failed - failures.size()}\n"
            }
            md << '\n'
        }
        if (r.buildUrl) {
            md << "Полный лог: ${r.buildUrl}console\n"
        }
        return shorten(md.toString(), CHECK_FIELD_MAX)
    }

    /** PR comment: summary and details of the latest build of the PR. */
    @NonCPS
    static String comment(Map r) {
        String footer = '\n---\n<sub>Отчёт Jenkins. Комментарий обновляется после каждой сборки этого PR.</sub>\n'
        String details = text(r)
        String body = summary(r) + (details ? '\n' + details : '')
        int room = COMMENT_MAX - COMMENT_MARKER.length() - footer.length() - 1
        return COMMENT_MARKER + '\n' + shorten(body, room) + footer
    }

    // ── small helpers ────────────────────────────────────────────────────────

    /** owner/name from an https or ssh GitHub remote, null for anything else. */
    @NonCPS
    static String repoSlugFromUrl(String url) {
        def m = ((url ?: '').trim() =~ /^(?:https?:\/\/(?:[^@\/]+@)?github\.com\/|git@github\.com:|ssh:\/\/git@github\.com\/)([A-Za-z0-9_.-]+)\/([A-Za-z0-9_.-]+?)(?:\.git)?\/?$/)
        return m.find() ? "${m.group(1)}/${m.group(2)}".toString() : null
    }

    @NonCPS
    static String humanDuration(Long ms) {
        if (ms == null || ms < 0) {
            return '—'
        }
        long sec = Math.round(ms / 1000.0d)
        if (sec < 1) {
            return '<1 с'
        }
        if (sec < 60) {
            return "${sec} с".toString()
        }
        long min = sec.intdiv(60)
        if (min < 60) {
            long rest = sec % 60
            return rest ? "${min} мин ${rest} с".toString() : "${min} мин".toString()
        }
        long h = min.intdiv(60)
        long restMin = min % 60
        return restMin ? "${h} ч ${restMin} мин".toString() : "${h} ч".toString()
    }

    @NonCPS
    static String resultIcon(String result) {
        switch (result) {
            case 'SUCCESS': return '✅'
            case 'FAILURE': return '❌'
            case 'UNSTABLE': return '⚠️'
            case 'ABORTED': return '⏹'
            case 'NOT_BUILT': return '⏭'
            default: return '•'
        }
    }

    @NonCPS
    static String shorten(String s, int max) {
        if (s == null) {
            return ''
        }
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + '…'
    }

    /** Safe inside a markdown table cell. */
    @NonCPS
    static String cell(Object o) {
        return ((o ?: '') as String).replace('\r', ' ').replace('\n', ' ').replace('|', '\\|').replace('`', "'")
    }

    @NonCPS
    static String fence(List<String> lines) {
        StringBuilder b = new StringBuilder('```text\n')
        for (String l : lines) {
            b << l.replace('```', 'ʼʼʼ') << '\n'
        }
        return b.append('```\n\n').toString()
    }
}
