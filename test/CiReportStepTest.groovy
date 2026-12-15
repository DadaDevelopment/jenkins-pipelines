import groovy.json.JsonOutput
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
import ru.dada.ci.CiReport

/**
 * Headless checks for vars/ciReport.groovy with the Jenkins steps mocked:
 * what start/track/finish hand to junit, the GitHub commit status, the PR
 * comment and publishChecks for a green, a red and an aborted build, and that
 * reporting never fails the build. GitHub is faked at _githubApi. Run with:
 *   groovy -cp src:test/stubs test/CiReportStepTest.groovy
 */

int failures = 0
def check = { String name, boolean ok, Object detail = '' ->
    if (ok) {
        println "PASS ${name}"
    } else {
        failures++
        println "FAIL ${name}"
        println "  ${detail}"
    }
}

String ts = '[2026-12-14T19:47:07.658Z] '
List<String> redLog = [
        "${ts}[Pipeline] { (Checkout)",
        "${ts}[Pipeline] }",
        "${ts}[Pipeline] // stage",
        "${ts}[Pipeline] { (Typecheck)",
        "${ts}+ yarn run typecheck",
        "${ts}src/api/x.ts(6,39): error TS2339: Property 'MeetingOverviewOut' does not exist.",
        "${ts}script returned exit code 2",
        "${ts}[Pipeline] }",
        "${ts}[Pipeline] // stage",
].collect { it.toString() }

/** Loads the step with every Jenkins collaborator replaced; returns [step, calls]. */
def load = { Map opts = [:] ->
    Map calls = [junit: [], checks: [], echo: [], status: [], api: [], comments: []]
    def binding = new Binding()
    Map env = [
            JOB_NAME     : 'DAAD/react.profi-ru/PR-24',
            BUILD_NUMBER : '7',
            BUILD_URL    : 'https://jenkins.example/job/DAAD/job/react.profi-ru/job/PR-24/7/',
            CHANGE_ID    : '24',
            CHANGE_TARGET: 'master',
            CHANGE_URL   : 'https://github.com/DadaDevelopment/react.profi-ru/pull/24',
    ]
    if (opts.branchBuild) {
        env = [JOB_NAME: 'DAAD/react.profi-ru/master', BUILD_NUMBER: '3', BUILD_URL: 'https://jenkins.example/job/DAAD/job/react.profi-ru/job/master/3/']
    }
    binding.setVariable('env', env)
    binding.setVariable('currentBuild', [currentResult: opts.currentResult ?: 'SUCCESS', duration: 206000L])
    binding.setVariable('junit', { Map a ->
        if (opts.junitThrows) {
            throw new IllegalStateException('no junit plugin')
        }
        calls.junit << a
    })
    binding.setVariable('publishChecks', { Map a ->
        if (opts.checksThrows) {
            throw new NoSuchMethodError('No such DSL method publishChecks')
        }
        calls.checks << a
    })
    binding.setVariable('echo', { s -> calls.echo << s.toString() })
    binding.setVariable('_pipelineBranchName', { -> 'PR-24' })
    binding.setVariable('_safeGitValue', { cmd -> opts.gitValues?.get(cmd) ?: '' })

    def step = new GroovyShell(this.class.classLoader, binding).parse(new File('vars/ciReport.groovy'))
    step.metaClass._headSha = { -> opts.containsKey('sha') ? opts.sha : 'abcdef1234567890' }
    step.metaClass._repoSlug = { -> opts.containsKey('repo') ? opts.repo : 'DadaDevelopment/react.profi-ru' }
    step.metaClass._logTail = { int n -> opts.log ?: [] }
    step.metaClass._testSummary = { -> opts.tests }
    // Fake GitHub REST: statuses, the PR's comment list (opts.comments), create and update.
    step.metaClass._githubApi = { String cred, String method, String path, Object payload ->
        calls.api << [cred: cred, method: method, path: path, payload: payload]
        def st = path =~ /^\/repos\/(.+)\/statuses\/(.+)$/
        if (method == 'POST' && st.matches()) {
            calls.status << [cred: cred, repo: st.group(1), sha: st.group(2), state: payload.state, context: payload.context, description: payload.description, url: payload.target_url]
            return opts.statusBody ? [code: 403, body: opts.statusBody] : [code: 201, body: '{}']
        }
        if (method == 'GET' && path.contains('/comments?')) {
            if (opts.commentsError) {
                return [error: opts.commentsError]
            }
            int page = (path =~ /page=(\d+)$/)[0][1] as int
            List all = opts.comments ?: []
            return [code: 200, body: JsonOutput.toJson(all.drop((page - 1) * 100).take(100))]
        }
        if (method == 'POST' && path.endsWith('/comments')) {
            calls.comments << [op: 'create', cred: cred, path: path, body: payload.body]
            return [code: 201, body: '{"id": 99}']
        }
        if (method == 'PATCH') {
            calls.comments << [op: 'update', cred: cred, path: path, body: payload.body]
            return [code: 200, body: '{}']
        }
        return [code: 404, body: "unexpected ${method} ${path}"]
    }
    return [step, calls]
}

// ── green build with tests ───────────────────────────────────────────────────
def (step, calls) = load(tests: [total: 953, failed: 0, skipped: 4, failures: []])
def report = step.start(project: 'react-profi', junit: 'test-results/**/*.xml')
check('start: defaults', report.statusContext == 'jenkins/report' && report.statusCredentialsId == 'gh-token' && report.checksName == 'Jenkins report' && report.logExcerpt == true, report)
def returned = step.track(report, 'Checkout') { 'body-value' }
step.track(report, 'Tests') { null }
check('track: returns the body value', returned == 'body-value', returned)
check('track: records stages in order', report.stages*.name == ['Checkout', 'Tests'] && report.stages*.result == ['SUCCESS', 'SUCCESS'], report.stages)
check('track: records durations', report.stages.every { it.durationMs instanceof Number && it.durationMs >= 0 }, report.stages)
step.finish(report: report, error: null, failedStage: 'Tests', commitAuthor: 'keksmd', commitMessage: 'feat: x')
check('green: junit recorded once', calls.junit.size() == 1, calls.junit)
check('green: junit pattern and no UNSTABLE flip', calls.junit[0]?.testResults == 'test-results/**/*.xml' && calls.junit[0]?.skipMarkingBuildUnstable == true && calls.junit[0]?.allowEmptyResults == true, calls.junit)
check('green: junit publishes the Tests check', calls.junit[0]?.skipPublishingChecks == false && calls.junit[0]?.checksName == 'Tests', calls.junit)
check('green: one commit status', calls.status.size() == 1, calls.status)
def st = calls.status[0] ?: [:]
check('green: status target', st.repo == 'DadaDevelopment/react.profi-ru' && st.sha == 'abcdef1234567890' && st.cred == 'gh-token' && st.context == 'jenkins/report', st)
check('green: status success with passed (953 - 4 skipped) and skipped', st.state == 'success' && st.description.contains('949') && st.description.contains('4'), st.description)
check('green: status links the build', st.url == 'https://jenkins.example/job/DAAD/job/react.profi-ru/job/PR-24/7/', st.url)
check('green: status description fits GitHub', st.description.length() <= 140, st.description?.length())
check('green: check run published', calls.checks.size() == 1 && calls.checks[0].name == 'Jenkins report' && calls.checks[0].conclusion == 'SUCCESS', calls.checks)
check('green: check summary has the stage table', calls.checks[0]?.summary?.contains('| Этап |') && calls.checks[0]?.summary?.contains('Checkout'), calls.checks[0]?.summary)
check('green: no log excerpt on success', !calls.checks[0]?.text?.contains('```'), calls.checks[0]?.text)
check('green: echo names the status', calls.echo.any { it.contains('jenkins/report -> DadaDevelopment/react.profi-ru@abcdef1234567890') }, calls.echo)
check('green, no earlier report: no PR comment', calls.comments.isEmpty(), calls.comments)
check('green, no earlier report: comments were looked up', calls.api.any { it.method == 'GET' && it.path == '/repos/DadaDevelopment/react.profi-ru/issues/24/comments?per_page=100&page=1' }, calls.api)
check('green, no earlier report: echoed', calls.echo.any { it.contains('PR comment not needed') }, calls.echo)

// ── red build: failing stage, error and log excerpt ──────────────────────────
(step, calls) = load(log: redLog, tests: null)
report = step.start(project: 'react-profi', junit: 'test-results/**/*.xml')
step.track(report, 'Checkout') {}
def thrown = null
try {
    step.track(report, 'Typecheck') { throw new hudson.AbortException('script returned exit code 2') }
} catch (e) {
    thrown = e
}
check('track: rethrows the stage error', thrown instanceof hudson.AbortException, thrown)
check('track: marks the stage failed', report.stages*.result == ['SUCCESS', 'FAILURE'], report.stages)
step.finish(report: report, error: thrown, failedStage: 'Typecheck', commitAuthor: 'keksmd', commitMessage: 'feat: x')
st = calls.status[0] ?: [:]
check('red: status failure', st.state == 'failure', st)
check('red: status names stage and first error', st.description?.startsWith('✗ Typecheck') && st.description.contains('TS2339'), st.description)
check('red: check conclusion FAILURE', calls.checks[0]?.conclusion == 'FAILURE', calls.checks)
check('red: check text carries the error lines', calls.checks[0]?.text?.contains("error TS2339: Property 'MeetingOverviewOut'"), calls.checks[0]?.text)
check('red: check text links the console', calls.checks[0]?.text?.contains('PR-24/7/console'), calls.checks[0]?.text)
check('red: one PR comment created', calls.comments.size() == 1 && calls.comments[0].op == 'create' && calls.comments[0].path == '/repos/DadaDevelopment/react.profi-ru/issues/24/comments', calls.comments)
def body = (calls.comments[0]?.body ?: '') as String
check('red comment: marked for later updates', body.startsWith(CiReport.COMMENT_MARKER), body.take(80))
check('red comment: stage table, error lines and console link', body.contains('| Этап |') && body.contains('Typecheck') && body.contains("error TS2339: Property 'MeetingOverviewOut'") && body.contains('PR-24/7/console'), body)
check('red comment: says it is the Jenkins report', body.contains('Отчёт Jenkins'), body)
check('red comment: same credential as the status', calls.comments[0]?.cred == 'gh-token', calls.comments)
check('red comment: echoed', calls.echo.any { it.contains('PR comment created') }, calls.echo)

// ── red build without log excerpts ───────────────────────────────────────────
(step, calls) = load(log: redLog)
report = step.start(project: 'p', logExcerpt: false)
step.finish(report: report, error: new hudson.AbortException('script returned exit code 2'), failedStage: 'Typecheck')
check('logExcerpt=false: no log lines in the check', !calls.checks[0]?.text?.contains('TS2339'), calls.checks[0]?.text)
check('logExcerpt=false: no log lines in the status', !calls.status[0]?.description?.contains('TS2339'), calls.status[0]?.description)
check('no junit pattern: junit not called', calls.junit.isEmpty(), calls.junit)

// ── failing tests are the reason ─────────────────────────────────────────────
(step, calls) = load(log: redLog, tests: [total: 10, failed: 2, skipped: 0, failures: [
        [name: 'tests/api.test.ts > creates a meeting', message: 'expected 201, got 503'],
        [name: 'tests/api.test.ts > lists radar', message: 'timeout'],
]])
report = step.start(project: 'p', junit: 'test-results/**/*.xml')
step.finish(report: report, error: new hudson.AbortException('script returned exit code 1'), failedStage: 'Tests')
check('failed tests: status names the test', calls.status[0]?.description?.contains('creates a meeting'), calls.status[0]?.description)
check('failed tests: check lists failures', calls.checks[0]?.text?.contains('expected 201, got 503'), calls.checks[0]?.text)

// ── aborted build ────────────────────────────────────────────────────────────
(step, calls) = load()
report = step.start(project: 'p')
try {
    step.track(report, 'Build') { throw new FlowInterruptedException() }
} catch (e) {
    thrown = e
}
check('abort: stage marked ABORTED', report.stages[0]?.result == 'ABORTED', report.stages)
step.finish(report: report, error: thrown, failedStage: 'Build')
check('abort: status error', calls.status[0]?.state == 'error', calls.status)
check('abort: check CANCELED', calls.checks[0]?.conclusion == 'CANCELED', calls.checks)
check('abort, no earlier report: no PR comment', calls.comments.isEmpty(), calls.comments)

// ── UNSTABLE without an exception ────────────────────────────────────────────
(step, calls) = load(currentResult: 'UNSTABLE')
report = step.start(project: 'p')
step.finish(report: report)
check('unstable: status failure', calls.status[0]?.state == 'failure', calls.status)
check('unstable: PR comment created', calls.comments*.op == ['create'], calls.comments)

// ── PR comment: the earlier report is rewritten, wherever it is ──────────────
List others = (1..149).collect { [id: it, body: "review note ${it}"] }
others[10] = [id: 511, body: CiReport.COMMENT_MARKER + '\nold red report']
others[120] = [id: 555, body: CiReport.COMMENT_MARKER + '\nnewer red report']
(step, calls) = load(comments: others, tests: [total: 3, failed: 0, skipped: 0, failures: []])
report = step.start(project: 'p')
step.finish(report: report)
check('green after red: latest report comment updated', calls.comments.size() == 1 && calls.comments[0].op == 'update' && calls.comments[0].path == '/repos/DadaDevelopment/react.profi-ru/issues/comments/555', calls.comments)
check('green after red: both comment pages read', calls.api.count { it.method == 'GET' } == 2, calls.api*.path)
check('green after red: comment turns green', calls.comments[0]?.body?.startsWith(CiReport.COMMENT_MARKER) && calls.comments[0]?.body?.contains('прошла'), calls.comments[0]?.body)
check('green after red: echoed', calls.echo.any { it.contains('PR comment updated (555)') }, calls.echo)

(step, calls) = load(comments: [[id: 7, body: CiReport.COMMENT_MARKER]])
report = step.start(project: 'p')
try {
    step.track(report, 'Build') { throw new FlowInterruptedException() }
} catch (ignored) {
}
step.finish(report: report, error: new FlowInterruptedException(), failedStage: 'Build')
check('abort after red: report comment updated', calls.comments*.op == ['update'], calls.comments)

(step, calls) = load()
report = step.start(project: 'p', prComment: 'always')
step.finish(report: report)
check("prComment='always': green build creates the comment", calls.comments*.op == ['create'], calls.comments)

(step, calls) = load(currentResult: 'FAILURE')
report = step.start(project: 'p', prComment: '')
step.finish(report: report)
check("prComment='': no comment and no lookup", calls.comments.isEmpty() && !calls.api.any { it.path.contains('/comments') }, calls.api*.path)

(step, calls) = load(branchBuild: true, currentResult: 'FAILURE')
report = step.start(project: 'p')
step.finish(report: report)
check('branch build: no PR comment calls', !calls.api.any { it.path.contains('/comments') } && calls.status.size() == 1, calls.api*.path)

(step, calls) = load(currentResult: 'FAILURE', commentsError: 'GET /repos/x/issues/24/comments: ConnectException')
report = step.start(project: 'p')
step.finish(report: report)
check('comments unreadable: echoed, nothing posted', calls.comments.isEmpty() && calls.echo.any { it.contains('PR comment not posted, comments not read') }, calls.echo)
check('comments unreadable: check run still published', calls.checks.size() == 1, calls.checks)

// ── switches and degraded environments ───────────────────────────────────────
(step, calls) = load()
report = step.start(project: 'p', statusContext: '', checksName: '')
step.finish(report: report)
check('statusContext="": no status', calls.status.isEmpty(), calls.status)
check('checksName="": no check run', calls.checks.isEmpty(), calls.checks)

(step, calls) = load(repo: null, sha: null, gitValues: [
        'git rev-parse HEAD'               : '1111111222222233333334444444555555566666',
        'git config --get remote.origin.url': 'https://github.com/DadaDevelopment/python.profi-ru.git',
])
report = step.start(project: 'p')
step.finish(report: report)
check('fallback: repo and sha from git', calls.status[0]?.repo == 'DadaDevelopment/python.profi-ru' && calls.status[0]?.sha == '1111111222222233333334444444555555566666', calls.status)

(step, calls) = load(repo: null, sha: null, gitValues: ['git config --get remote.origin.url': 'https://gitlab.example/x/y.git'])
report = step.start(project: 'p')
step.finish(report: report)
check('unknown repo: status skipped with a note', calls.status.isEmpty() && calls.echo.any { it.contains('commit status skipped') }, calls.echo)
check('unknown repo: check run still published', calls.checks.size() == 1, calls.checks)

(step, calls) = load(statusBody: 'Resource not accessible')
report = step.start(project: 'p')
step.finish(report: report)
check('status refused: echoed, not thrown', calls.echo.any { it.contains('commit status not posted: GitHub answered 403') }, calls.echo)

(step, calls) = load(junitThrows: true)
report = step.start(project: 'p', junit: '*.xml')
step.finish(report: report)
check('junit failure: echoed and report continues', calls.echo.any { it.contains('junit not recorded') } && calls.status.size() == 1, calls.echo)

(step, calls) = load(checksThrows: true)
report = step.start(project: 'p')
def finishError = null
try {
    step.finish(report: report, error: null)
} catch (e) {
    finishError = e
}
check('publishChecks missing: finish does not throw', finishError == null, finishError)
check('publishChecks missing: status already posted', calls.status.size() == 1, calls.status)
check('publishChecks missing: echoed', calls.echo.any { it.startsWith('ci report skipped') }, calls.echo)

// ── tests recorded before a stage that wipes the workspace ──────────────────
(step, calls) = load()
report = step.start(project: 'p', junit: 'test-results.xml')
step.recordTests(report)
step.recordTests(report)
check('recordTests: junit recorded once', calls.junit.size() == 1 && calls.junit[0].testResults == 'test-results.xml', calls.junit)
step.finish(report: report)
check('recordTests: finish does not record again', calls.junit.size() == 1, calls.junit)
check('recordTests: report still posted', calls.status.size() == 1, calls.status)
(step, calls) = load(junitThrows: true)
report = step.start(project: 'p', junit: '*.xml')
step.recordTests(report)
check('recordTests: junit failure echoed, not thrown', calls.echo.any { it.contains('junit not recorded') }, calls.echo)
step.recordTests(null)

step.finish([:])
step.finish(report: null)
check('finish without a report is a no-op', true)

// Groovy puts named arguments first: the old positional form must not pass silently.
(step, calls) = load()
report = step.start(project: 'p')
def misuse = null
try {
    step.finish(report, error: null)
} catch (MissingMethodException e) {
    misuse = e
}
check('finish(report, k: v) is rejected, not mis-bound', misuse != null && calls.status.isEmpty(), misuse)

if (failures) {
    println "${failures} FAILED"
    System.exit(1)
}
println 'ALL PASSED'
