import ru.dada.ci.CiReport

/**
 * Headless checks for the per-build GitHub report. Run with:
 *   groovy -cp src:test/stubs test/CiReportTest.groovy
 */

int failures = 0
def check = { String name, boolean ok, String detail ->
    if (ok) {
        println "PASS ${name}"
    } else {
        failures++
        println "FAIL ${name}"
        println "  ${detail}"
    }
}

// Shape of a real console log (react.profi-ru PR-24 #1): timestamper prefix,
// hidden console notes, nested blocks, the failing stage, then post-failure noise.
String ts = '[2026-12-14T19:47:07.658Z] '
List<String> log = [
        "${ts}[Pipeline] { (Install deps)",
        "${ts}+ yarn install --immutable",
        "${ts}➤ YN0000: Done with warnings in 12s",
        "${ts}[Pipeline] }",
        "${ts}[Pipeline] // stage",
        "${ts}[Pipeline] { (Typecheck / Lint / Build / Tests)",
        "${ts}[Pipeline] withEnv",
        "${ts}[Pipeline] {",
        "${ts}[Pipeline] sh",
        "${ts}+ yarn run typecheck",
        "${ts}src/api/endpoints/eventMeeting.ts(6,39): error TS2339: Property 'MeetingOverviewOut' does not exist on type '{ AcceptInviteIn: { token: string; password: string; }; }'.",
        "${ts}src/api/endpoints/eventMeeting.ts(7,39): error TS2339: Property 'MaterialAdminOut' does not exist.",
        "${ts}src/api/endpoints/showcaseRadar.ts(3,1): error TS2339: Property 'RadarOut' does not exist.",
        "${ts}Found 0 errors in 0 files.",
        "${ts}curl -H 'Authorization: Bearer ghp_abcdefghijklmnopqrstuvwxyz0123456789' https://x",
        "${ts}DB_URL=postgresql://app:s3cretPass@db:5432/x",
        "${ts}\u001B[8mha:////4NLHmNdGAAzkqnfrX2mjaQmNF5GiswkzagAlVeaOPqE0AAAAtx+LCAAAAAAAAP9d\u001B[0mscript returned exit code 2",
        "${ts}[Pipeline] }",
        "${ts}[Pipeline] // withEnv",
        "${ts}[Pipeline] }",
        "${ts}[Pipeline] // stage",
        "${ts}[Pipeline] echo",
        "${ts}ci failure webhook failed: hudson.AbortException: script returned exit code 22",
        "${ts}+ rm -f .ci-failed-payload.json",
].collect { it.toString() }

// ── cleanup ──────────────────────────────────────────────────────────────────
check('timestamp prefix removed', CiReport.cleanLine("${ts}+ yarn run typecheck".toString()) == '+ yarn run typecheck',
        CiReport.cleanLine("${ts}+ yarn run typecheck".toString()))
check('hidden console note removed',
        CiReport.cleanLine("\u001B[8mha:////AAAA+/=\u001B[0mhello") == 'hello',
        CiReport.cleanLine("\u001B[8mha:////AAAA+/=\u001B[0mhello"))

// ── redaction ────────────────────────────────────────────────────────────────
String r1 = CiReport.redact("Authorization: Bearer abc.def.ghi")
check('auth header masked', r1 == 'Authorization: Bearer ****', r1)
String r2 = CiReport.redact('token ghp_abcdefghijklmnopqrstuvwxyz0123456789 here')
check('github token masked', !r2.contains('ghp_') && r2.contains('****'), r2)
String r3 = CiReport.redact('DB_URL=postgresql://app:s3cretPass@db:5432/x')
check('url password masked', r3 == 'DB_URL=postgresql://app:****@db:5432/x', r3)
String r4 = CiReport.redact('password=hunter2hunter2 next')
check('key=value secret masked', r4 == 'password=**** next', r4)
String r5 = CiReport.redact("{ token: string; password: string; }")
check('type annotations left readable', r5 == "{ token: string; password: string; }", r5)

// ── stage segment ────────────────────────────────────────────────────────────
List<String> seg = CiReport.stageSegment(log, 'Typecheck / Lint / Build / Tests')
check('segment starts inside the failed stage', seg[0] == '[Pipeline] withEnv', "${seg[0]}")
check('segment stops at the stage end', !seg.any { it.contains('ci failure webhook') }, seg.join(' | '))
check('segment excludes earlier stages', !seg.any { it.contains('yarn install') }, seg.join(' | '))
List<String> fallback = CiReport.stageSegment(log, 'No Such Stage')
check('unknown stage falls back to the tail', fallback.size() == log.size(), "${fallback.size()}")

List<String> nested = [
        '[Pipeline] { (Outer)', '[Pipeline] { (Inner)', 'inner line', '[Pipeline] // stage',
        'outer line after inner', '[Pipeline] // stage', 'after outer',
]
List<String> nseg = CiReport.stageSegment(nested, 'Outer')
check('nested stage does not end the outer one', nseg.contains('outer line after inner') && !nseg.contains('after outer'),
        nseg.join(' | '))

// ── highlights / tail ────────────────────────────────────────────────────────
List<String> hl = CiReport.highlights(seg)
check('compiler errors are highlighted', hl.size() == 3 && hl[0].startsWith('src/api/endpoints/eventMeeting.ts(6,39): error TS2339'),
        hl.join(' | '))
check('"0 errors" summary is not highlighted', !hl.any { it.contains('Found 0 errors') }, hl.join(' | '))
check('shell trace is not highlighted', !hl.any { it.startsWith('+ ') }, hl.join(' | '))
List<String> many = (1..40).collect { "x.ts(${it},1): error TS1005: ';' expected".toString() }
List<String> capped = CiReport.highlights(many)
check('highlights are capped with a counter', capped.size() == CiReport.HIGHLIGHT_LINES + 1 && capped[-1].contains('ещё 15'),
        "${capped.size()} ${capped[-1]}")
List<String> tl = CiReport.tail(seg)
check('tail keeps the failing command', tl.contains('+ yarn run typecheck'), tl.join(' | '))
check('tail is redacted', !tl.any { it.contains('ghp_') || it.contains('s3cretPass') }, tl.join(' | '))
check('tail drops [Pipeline] noise', !tl.any { it.startsWith('[Pipeline]') }, tl.join(' | '))

// ── status line ──────────────────────────────────────────────────────────────
Map failed = [
        result      : 'FAILURE',
        project     : 'profi',
        job         : 'DAAD/react-profi-ru/PR-24',
        buildNumber : '1',
        buildUrl    : 'https://jenkins.example/job/DAAD/job/react-profi-ru/job/PR-24/1/',
        changeId    : '24',
        changeTarget: 'master',
        changeUrl   : 'https://github.com/DadaDevelopment/react.profi-ru/pull/24',
        commit      : '6e2857ed419910875a316c58c149284a1d106e1c',
        commitAuthor: 'dev',
        commitMessage: 'feat(superadmin): event desk | radar',
        durationMs  : 206003L,
        failedStage : 'Typecheck / Lint / Build / Tests',
        error       : 'hudson.AbortException: script returned exit code 2',
        stages      : [
                [name: 'Checkout', result: 'SUCCESS', durationMs: 38000L],
                [name: 'Typecheck / Lint / Build / Tests', result: 'FAILURE', durationMs: 51000L],
        ],
        logLines    : log,
]
String desc = CiReport.statusDescription(failed)
check('failure status names stage and first error', desc.startsWith('✗ Typecheck / Lint / Build / Tests: src/api/endpoints/eventMeeting.ts(6,39): error TS2339'),
        desc)
check('status fits GitHub 140-char limit', desc.length() <= 140, "${desc.length()}")
check('failure maps to failure state', CiReport.statusState('FAILURE') == 'failure', CiReport.statusState('FAILURE'))
check('abort maps to error state', CiReport.statusState('ABORTED') == 'error', CiReport.statusState('ABORTED'))

Map testsFailed = failed + [tests: [total: 955, failed: 3, skipped: 2, failures: [[name: 'auth › rejects bad token', message: 'expected 401\n  at x']]]]
String tdesc = CiReport.statusDescription(testsFailed)
check('failed tests win over log lines', tdesc.contains('упало тестов: 3 из 955') && tdesc.contains('auth › rejects bad token'), tdesc)

Map ok = [result: 'SUCCESS', durationMs: 125000L, tests: [total: 953, failed: 0, skipped: 2]]
String okDesc = CiReport.statusDescription(ok)
check('success status shows passed tests and duration', okDesc == '✓ Тесты прошли: 951, пропущено 2 · 2 мин 5 с', okDesc)
check('success without tests', CiReport.statusDescription([result: 'SUCCESS', durationMs: 4000L]) == '✓ Сборка прошла · 4 с',
        CiReport.statusDescription([result: 'SUCCESS', durationMs: 4000L]))
String noLog = CiReport.statusDescription([result: 'FAILURE', failedStage: 'Checkout', error: 'hudson.AbortException: Couldn\'t find any revision to build'])
check('no log falls back to the exception text', noLog == "✗ Checkout: Couldn't find any revision to build", noLog)

// ── check run ────────────────────────────────────────────────────────────────
String sum = CiReport.summary(testsFailed)
check('summary links the build', sum.contains('[DAAD/react-profi-ru/PR-24 #1](https://jenkins.example/'), sum)
check('summary links the PR and target', sum.contains('[PR #24](https://github.com/DadaDevelopment/react.profi-ru/pull/24) → `master`'), sum)
check('summary escapes pipes in table cells', sum.contains('event desk \\| radar'), sum)
check('summary has the stage table', sum.contains('| Typecheck / Lint / Build / Tests | ❌ | 51 с |'), sum)
check('summary has test totals', sum.contains('всего 955 · прошло 950 · упало 3 · пропущено 2'), sum)
String txt = CiReport.text(testsFailed)
check('text has error block in a fence', txt.contains('#### Ошибки этапа «Typecheck / Lint / Build / Tests»\n\n```text\nsrc/api/'), txt)
check('text lists failed tests', txt.contains('- `auth › rejects bad token` — expected 401'), txt)
check('text points to the full log', txt.contains('Полный лог: https://jenkins.example/job/DAAD/job/react-profi-ru/job/PR-24/1/console'), txt)
check('text never leaks the token', !txt.contains('ghp_abc') && !txt.contains('s3cretPass'), txt)
check('title for a failure', CiReport.title(failed).startsWith('Упала на этапе «Typecheck / Lint / Build / Tests»: src/api/'), CiReport.title(failed))
check('success text has no log section', !CiReport.text(ok).contains('#### Ошибки'), CiReport.text(ok))
check('conclusions', CiReport.checksConclusion('ABORTED') == 'CANCELED' && CiReport.checksConclusion('SUCCESS') == 'SUCCESS',
        CiReport.checksConclusion('ABORTED'))

// ── long TypeScript lines, no duplicate log ─────────────────────────────────
String tsType = "'{ AcceptInviteIn: { token: string; password: string; confirm_password: string; phone_number: string; first_name: string; last_name: string; email?: string | null | undefined; }; AcceptInviteOut: { ...; }; ... 457 more ...; }'"
List<String> tsLog = ["${ts}[Pipeline] { (Typecheck)", "${ts}+ yarn run typecheck"] +
        (1..30).collect { "${ts}src/api/endpoints/eventMeeting.ts(${it},39): error TS2339: Property 'Out${it}' does not exist on type ${tsType}.".toString() } +
        ["${ts}error Command failed with exit code 2.", "${ts}info Visit https://yarnpkg.com/en/docs/cli/run for documentation about this command.", "${ts}script returned exit code 2", "${ts}[Pipeline] }"]
String tsText = CiReport.text([result: 'FAILURE', failedStage: 'Typecheck', logLines: tsLog.collect { it.toString() }, buildUrl: 'https://j/'])
List<String> tsFenced = tsText.readLines().findAll { it.startsWith('src/') }
check('long error lines are cut to LINE_MAX', tsFenced && tsFenced.every { it.length() <= CiReport.LINE_MAX } && tsFenced[0].contains("Property 'Out1' does not exist"), tsFenced.take(1).toString())
check('each error line is listed once', tsText.count("Property 'Out2' does not exist") == 1, tsText)
String tsTail = tsText.contains('#### Конец лога') ? tsText.substring(tsText.indexOf('#### Конец лога')) : ''
check('log tail keeps the command and drops listed errors', tsTail.contains('без строк с ошибками') && tsTail.contains('+ yarn run typecheck') && !tsTail.contains('TS2339'), tsTail)
String noHl = CiReport.text([result: 'FAILURE', failedStage: 'Build', logLines: ["${ts}[Pipeline] { (Build)", "${ts}+ make", "${ts}Killed", "${ts}[Pipeline] }"].collect { it.toString() }])
check('without recognised errors the tail is the whole story', noHl.contains('#### Конец лога этапа «Build»\n') && noHl.contains('Killed'), noHl)

// ── PR comment ───────────────────────────────────────────────────────────────
String cm = CiReport.comment(testsFailed)
check('comment starts with the marker', cm.startsWith(CiReport.COMMENT_MARKER + '\n'), cm.take(60))
check('comment has summary and details', cm.contains('| Этап |') && cm.contains('#### Ошибки этапа') && cm.contains('auth › rejects bad token'), cm)
check('comment is labelled as the Jenkins report', cm.contains('Отчёт Jenkins'), cm)
check('comment never leaks the token', !cm.contains('ghp_abc') && !cm.contains('s3cretPass'), cm)
String okComment = CiReport.comment(ok)
check('green comment has no error section', okComment.startsWith(CiReport.COMMENT_MARKER) && !okComment.contains('#### Ошибки'), okComment)
String huge = CiReport.comment([result: 'FAILURE', tests: [total: 1, failed: 1, failures: [[name: 'x' * 70000, message: 'y' * 70000]]]])
check('huge comment fits GitHub and keeps marker and footer', huge.length() <= CiReport.COMMENT_MAX && huge.startsWith(CiReport.COMMENT_MARKER) && huge.contains('Отчёт Jenkins'), "length ${huge.length()}")

// ── helpers ──────────────────────────────────────────────────────────────────
[
        'https://github.com/DadaDevelopment/react.profi-ru.git'        : 'DadaDevelopment/react.profi-ru',
        'https://github.com/DadaDevelopment/react.profi-ru'            : 'DadaDevelopment/react.profi-ru',
        'https://x-token:abc@github.com/DadaDevelopment/argo-infra.git': 'DadaDevelopment/argo-infra',
        'git@github.com:DadaDevelopment/jenkins-pipelines.git'        : 'DadaDevelopment/jenkins-pipelines',
        'https://gitlab.com/a/b.git'                                   : null,
        ''                                                             : null,
].each { url, want ->
    String got = CiReport.repoSlugFromUrl(url)
    check("repo slug of '${url}'", got == want, "got ${got}")
}
[0L: '<1 с', 999L: '1 с', 59000L: '59 с', 60000L: '1 мин', 206003L: '3 мин 26 с', 3600000L: '1 ч', 3960000L: '1 ч 6 мин'].each { ms, want ->
    check("duration ${ms}", CiReport.humanDuration(ms) == want, CiReport.humanDuration(ms))
}
check('long summaries are cut under the GitHub limit',
        CiReport.text([result: 'FAILURE', tests: [total: 1, failed: 1, failures: [[name: 'x' * 70000, message: '']]]]).length() <= CiReport.CHECK_FIELD_MAX,
        'too long')

println(failures ? "${failures} FAILED" : 'ALL PASSED')
System.exit(failures ? 1 : 0)
