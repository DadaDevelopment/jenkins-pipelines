import com.cloudbees.groovy.cps.NonCPS
import groovy.json.JsonOutput
import ru.dada.ci.CiReport

/**
 * Per-build CI report on GitHub, for every pipeline of this library.
 *
 *   def report = ciReport.start(project: PROJECT_NAME, junit: 'test-results/**' + '/*.xml')
 *   ciReport.track(report, 'Build') { stage('Build') { ... } }
 *   ...
 *   finally { ciReport.finish(report: report, error: caught, failedStage: currentStageName) }
 *
 * finish() records JUnit XML (when the pipeline names a pattern), then puts the
 * outcome where a reviewer looks:
 *  - commit status `jenkins/report`: one line with the failed stage and the
 *    first error, or the test totals on success. Posted with the gh-token
 *    credential the DAAD org folder already uses, so it works today.
 *  - check run `Jenkins report`: metadata, stage table, error lines and log tail
 *    of the failed stage, failed tests (src/ru/dada/ci/CiReport.groovy). Sent
 *    through the checks-api publishChecks step. GitHub accepts check runs only
 *    from a GitHub App, so it appears once the github-checks plugin is installed
 *    and the org folder scans with GitHub App credentials; until then the step
 *    has no publisher and does nothing.
 * Reporting never changes the build result: its own errors are echoed and dropped.
 *
 * start() options (all optional):
 *   junit               Ant pattern(s) of JUnit XML to record; '' = none
 *   statusContext       commit-status context; '' turns the status off
 *   statusCredentialsId username/password credential with a GitHub token
 *   checksName          check-run name; '' turns the check off
 *   logExcerpt          false keeps log lines out of GitHub (status and check)
 */

def start(Map args = [:]) {
    return [
            project            : ((args.project ?: '') as String).trim(),
            junit              : ((args.junit ?: '') as String).trim(),
            statusContext      : _opt(args, 'statusContext', 'jenkins/report'),
            statusCredentialsId: _opt(args, 'statusCredentialsId', 'gh-token'),
            checksName         : _opt(args, 'checksName', 'Jenkins report'),
            logExcerpt         : args.containsKey('logExcerpt') ? (args.logExcerpt as boolean) : true,
            stages             : [],
    ]
}

/** Runs body and records the stage's name, result and duration in the report. */
def track(Map report, String name, Closure body) {
    long startedAt = System.currentTimeMillis()
    String result = 'SUCCESS'
    try {
        return body()
    } catch (e) {
        result = _isAbort(e) ? 'ABORTED' : 'FAILURE'
        throw e
    } finally {
        if (report != null) {
            report.stages << [name: name, result: result, durationMs: System.currentTimeMillis() - startedAt]
        }
    }
}

/**
 * Publishes the report. Call from the pipeline's finally block, inside the node,
 * with the exception the build failed with (null on success).
 *   args: report (from start), error, failedStage, commitAuthor, commitMessage
 * All arguments are named: Groovy hands named arguments over as the first
 * parameter, so finish(report, error: e) would swap the two maps.
 */
def finish(Map args) {
    Map report = args?.report as Map
    if (report == null) {
        return
    }
    try {
        String result = _resultOf(args.error)
        _recordJunit(report)

        Map data = [
                result       : result,
                project      : report.project,
                job          : env.JOB_NAME,
                buildNumber  : env.BUILD_NUMBER,
                buildUrl     : env.BUILD_URL,
                branch       : _pipelineBranchName(),
                changeId     : env.CHANGE_ID,
                changeTarget : env.CHANGE_TARGET,
                changeUrl    : env.CHANGE_URL,
                commitAuthor : args.commitAuthor,
                commitMessage: args.commitMessage,
                durationMs   : currentBuild.duration,
                stages       : report.stages,
                failedStage  : result == 'SUCCESS' ? null : args.failedStage,
                error        : args.error ? args.error.toString() : '',
                tests        : _testSummary(),
                logLines     : (report.logExcerpt && result != 'SUCCESS') ? _logTail(1500) : [],
        ]
        data.commit = _headSha() ?: _safeGitValue('git rev-parse HEAD')
        String repo = _repoSlug() ?: CiReport.repoSlugFromUrl(_safeGitValue('git config --get remote.origin.url'))

        if (report.statusContext && report.statusCredentialsId) {
            if (repo && data.commit) {
                String problem = _postStatus(
                        report.statusCredentialsId as String,
                        repo,
                        data.commit as String,
                        CiReport.statusState(result),
                        report.statusContext as String,
                        CiReport.statusDescription(data),
                        (env.BUILD_URL ?: '') as String,
                )
                echo(problem ? "ci report: commit status not posted: ${problem}" : "ci report: ${report.statusContext} -> ${repo}@${data.commit}")
            } else {
                echo "ci report: commit status skipped, repo '${repo}' / commit '${data.commit}' unknown"
            }
        }

        if (report.checksName) {
            publishChecks(
                    name: report.checksName,
                    title: CiReport.title(data),
                    summary: CiReport.summary(data),
                    text: CiReport.text(data),
                    conclusion: CiReport.checksConclusion(result),
                    detailsURL: (env.BUILD_URL ?: '') as String,
            )
        }
    } catch (Throwable e) {
        // Throwable: a missing step (publishChecks without checks-api) is a NoSuchMethodError
        echo "ci report skipped: ${e}"
    }
}

// ── internals ────────────────────────────────────────────────────────────────

String _opt(Map args, String key, String dflt) {
    return args.containsKey(key) ? ((args[key] ?: '') as String).trim() : dflt
}

String _resultOf(Object error) {
    if (error == null) {
        return (currentBuild.currentResult ?: 'SUCCESS') as String
    }
    return _isAbort(error) ? 'ABORTED' : 'FAILURE'
}

@NonCPS
boolean _isAbort(Object e) {
    return e instanceof org.jenkinsci.plugins.workflow.steps.FlowInterruptedException || e instanceof InterruptedException
}

def _recordJunit(Map report) {
    if (!report.junit) {
        return
    }
    try {
        junit(
                testResults: report.junit,
                allowEmptyResults: true,
                // the pipeline already fails on red tests; do not flip a deploy build to UNSTABLE
                skipMarkingBuildUnstable: true,
                skipPublishingChecks: !report.checksName,
                checksName: 'Tests',
        )
    } catch (e) {
        echo "ci report: junit not recorded: ${e}"
    }
}

/** Head commit GitHub knows: the PR head for PR builds (also under merge strategy). */
@NonCPS
String _headSha() {
    def action = currentBuild.rawBuild.getAction(jenkins.scm.api.SCMRevisionAction)
    def rev = action?.revision
    if (rev == null) {
        return null
    }
    if (rev.metaClass.respondsTo(rev, 'getPullHash')) {
        return rev.pullHash as String
    }
    if (rev.metaClass.respondsTo(rev, 'getHash')) {
        return rev.hash as String
    }
    return null
}

/** owner/name of the GitHub repository the multibranch job was created for. */
@NonCPS
String _repoSlug() {
    def source = jenkins.scm.api.SCMSource.SourceByItem.findSource(currentBuild.rawBuild.parent)
    if (source != null && source.metaClass.respondsTo(source, 'getRepoOwner') && source.metaClass.respondsTo(source, 'getRepository')) {
        return "${source.repoOwner}/${source.repository}".toString()
    }
    return null
}

@NonCPS
List<String> _logTail(int lines) {
    List<String> out = []
    for (Object l : currentBuild.rawBuild.getLog(lines)) {
        out.add(l as String)
    }
    return out
}

/** Totals and the first failures of every junit step this build ran. */
@NonCPS
Map _testSummary() {
    def action = currentBuild.rawBuild.getAction(hudson.tasks.test.AbstractTestResultAction)
    if (action == null) {
        return null
    }
    List failures = []
    for (Object t : action.failedTests) {
        if (failures.size() >= CiReport.FAILED_TESTS_LISTED) {
            break
        }
        failures.add([
                name   : (t.fullDisplayName ?: t.fullName ?: '') as String,
                message: (t.errorDetails ?: t.errorStackTrace ?: '') as String,
        ])
    }
    return [total: action.totalCount as int, failed: action.failCount as int, skipped: action.skipCount as int, failures: failures]
}

/**
 * POST /repos/{repo}/statuses/{sha} from the controller with the token half of a
 * username/password credential. Returns null on success, else what went wrong.
 * The token is never echoed.
 */
@NonCPS
String _postStatus(String credentialsId, String repo, String sha, String state, String context, String description, String targetUrl) {
    def creds = com.cloudbees.plugins.credentials.CredentialsProvider.findCredentialById(
            credentialsId,
            com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials,
            currentBuild.rawBuild)
    if (creds == null) {
        return "credential ${credentialsId} not found"
    }
    Map payload = [state: state, context: context, description: description]
    if (targetUrl) {
        payload.target_url = targetUrl
    }
    def conn = hudson.ProxyConfiguration.open(new URL("https://api.github.com/repos/${repo}/statuses/${sha}"))
    conn.setRequestMethod('POST')
    conn.setConnectTimeout(10000)
    conn.setReadTimeout(20000)
    conn.setDoOutput(true)
    conn.setRequestProperty('Authorization', "Bearer ${creds.password.plainText}".toString())
    conn.setRequestProperty('Accept', 'application/vnd.github+json')
    conn.setRequestProperty('X-GitHub-Api-Version', '2022-11-28')
    conn.setRequestProperty('Content-Type', 'application/json; charset=utf-8')
    conn.outputStream.withWriter('UTF-8') { it << JsonOutput.toJson(payload) }
    int code = conn.responseCode
    if (code >= 200 && code < 300) {
        return null
    }
    String body = ''
    try {
        body = conn.errorStream?.getText('UTF-8') ?: ''
    } catch (ignored) {
    }
    return "GitHub answered ${code} ${CiReport.shorten(body.replaceAll(/\s+/, ' '), 200)}".toString()
}
