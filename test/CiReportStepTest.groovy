import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

/**
 * Headless checks for vars/ciReport.groovy with the Jenkins steps mocked:
 * what start/track/finish hand to junit, the GitHub commit status and
 * publishChecks for a green, a red and an aborted build, and that reporting
 * never fails the build. Run with:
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
    Map calls = [junit: [], checks: [], echo: [], status: []]
    def binding = new Binding()
    binding.setVariable('env', [
            JOB_NAME     : 'DAAD/react.profi-ru/PR-24',
            BUILD_NUMBER : '7',
            BUILD_URL    : 'https://jenkins.example/job/DAAD/job/react.profi-ru/job/PR-24/7/',
            CHANGE_ID    : '24',
            CHANGE_TARGET: 'master',
            CHANGE_URL   : 'https://github.com/DadaDevelopment/react.profi-ru/pull/24',
    ])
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
    step.metaClass._postStatus = { String cred, String repo, String sha, String state, String ctx, String desc, String url ->
        calls.status << [cred: cred, repo: repo, sha: sha, state: state, context: ctx, description: desc, url: url]
        return opts.statusProblem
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

// ── UNSTABLE without an exception ────────────────────────────────────────────
(step, calls) = load(currentResult: 'UNSTABLE')
report = step.start(project: 'p')
step.finish(report: report)
check('unstable: status failure', calls.status[0]?.state == 'failure', calls.status)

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

(step, calls) = load(statusProblem: 'GitHub answered 403 Resource not accessible')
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
