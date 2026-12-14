package com.cloudbees.groovy.cps

import java.lang.annotation.ElementType
import java.lang.annotation.Retention
import java.lang.annotation.RetentionPolicy
import java.lang.annotation.Target

/**
 * Headless stand-in for the groovy-cps annotation Jenkins provides, so classes
 * under src/ that mark pure helpers @NonCPS compile outside Jenkins:
 *   groovy -cp src:test/stubs test/CiReportTest.groovy
 */
@Retention(RetentionPolicy.RUNTIME)
@Target([ElementType.METHOD, ElementType.CONSTRUCTOR])
@interface NonCPS {
}
