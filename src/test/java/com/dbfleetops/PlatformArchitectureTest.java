package com.dbfleetops;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

import org.junit.jupiter.api.Test;

/** 도메인과 복구 경계가 구현 계층을 역참조하지 않는지 검증한다. */
class PlatformArchitectureTest {
    private final JavaClasses classes =
            new ClassFileImporter()
                    .withImportOption(new ImportOption.DoNotIncludeTests())
                    .importPackages("com.dbfleetops");

    @Test
    void domainDoesNotDependOnApplicationOrTransport() {
        noClasses()
                .that()
                .resideInAPackage("..domain..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "..application..", "..adapter..", "..infra..", "..api..", "..dto..")
                .because("도메인 규칙은 서비스 구현·저장소·요청 DTO와 독립적이어야 한다")
                .check(classes);
    }

    @Test
    void recoveryDoesNotDependOnHaImplementation() {
        noClasses()
                .that()
                .resideInAPackage("com.dbfleetops.recovery..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("com.dbfleetops.ha..")
                .because("복구는 전환 계약만 제공하고 HA 어댑터가 이를 구현한다")
                .check(classes);
    }

    @Test
    void domainModulesHaveNoCycles() {
        slices().matching("com.dbfleetops.(*).domain..").should().beFreeOfCycles().check(classes);
    }

    @Test
    void featureApplicationsDoNotDependOnTheirInboundAdapters() {
        noClasses()
                .that()
                .resideInAnyPackage(
                        "com.dbfleetops.topology.application..",
                        "com.dbfleetops.replication.application..",
                        "com.dbfleetops.ha.application..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.dbfleetops.topology.api..", "com.dbfleetops.topology.adapter..",
                        "com.dbfleetops.replication.api..", "com.dbfleetops.replication.adapter..",
                        "com.dbfleetops.ha.api..", "com.dbfleetops.ha.adapter..")
                .check(classes);
    }

    @Test
    void featureApplicationsOnlyUseDeclaredModules() {
        checkModuleDependencies("topology", "agent", "database", "operation");
        checkModuleDependencies("replication", "agent", "database", "operation", "topology");
        checkModuleDependencies(
                "ha",
                "agent",
                "backup",
                "database",
                "operation",
                "recovery",
                "replication",
                "topology");
        checkModuleDependencies("recovery", "backup", "database", "operation", "topology");
    }

    private void checkModuleDependencies(String module, String... dependencies) {
        String[] allowedPackages =
                java.util.stream.Stream.concat(
                                java.util.stream.Stream.of(module),
                                java.util.Arrays.stream(dependencies))
                        .map(name -> "com.dbfleetops." + name + "..")
                        .toArray(String[]::new);
        // recovery는 기존 평면 패키지이므로 Controller·저장소를 포함해 전체 경계를 검사한다.
        String source =
                "com.dbfleetops." + module + (module.equals("recovery") ? ".." : ".application..");
        noClasses()
                .that()
                .resideInAPackage(source)
                .should()
                .dependOnClassesThat(
                        resideInAnyPackage("com.dbfleetops..")
                                .and(not(resideInAnyPackage(allowedPackages))))
                .because("모듈의 새 참조는 명시된 업무 방향에 맞게 추가해야 한다")
                .check(classes);
    }
}
