package org.jenkinsci.plugins.workflow.steps

/** Compile-time stand-in for the workflow-step-api class, for headless groovyc checks. */
class FlowInterruptedException extends InterruptedException {
}
