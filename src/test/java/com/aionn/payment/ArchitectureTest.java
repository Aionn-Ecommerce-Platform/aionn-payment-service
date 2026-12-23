package com.aionn.payment;

import com.aionn.sharedkernel.testing.arch.SharedKernelArchRules;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Executable architecture rules. Unlike {@link SharedKernelArchRules} (a library of rules that
 * only runs when a test class invokes it), this class is picked up by JUnit 5 and fails the build
 * when a layer boundary is violated.
 */
@AnalyzeClasses(packages = "com.aionn.payment", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    /** Shared-kernel rules: no duplicated Money/PhoneNumber/ULID, no LocalDateTime, inject Clock. */
    @ArchTest
    static void sharedKernelRules(JavaClasses classes) {
        SharedKernelArchRules.checkAll(classes);
    }

    /** The domain model is the centre of the hexagon: it must not know about outer layers. */
    @ArchTest
    static final ArchRule DOMAIN_DOES_NOT_DEPEND_ON_OUTER_LAYERS = noClasses()
            .that().resideInAPackage("..domain..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("..application..", "..adapter..", "..infrastructure..", "..config..")
            .as("domain must not depend on application, adapter, infrastructure or config")
            .allowEmptyShould(true);

    /** Use cases orchestrate through ports; technical adapters/infrastructure are plugged in from outside. */
    @ArchTest
    static final ArchRule APPLICATION_DOES_NOT_DEPEND_ON_ADAPTERS_OR_INFRASTRUCTURE = noClasses()
            .that().resideInAPackage("..application..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("..adapter..", "..infrastructure..")
            .as("application must not depend on adapter or infrastructure")
            .allowEmptyShould(true);
}
