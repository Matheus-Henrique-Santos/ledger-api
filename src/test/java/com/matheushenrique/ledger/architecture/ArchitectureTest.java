package com.matheushenrique.ledger.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.matheushenrique.ledger", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule domainIsFrameworkFree = noClasses()
        .that().resideInAPackage("..domain..")
        .should().dependOnClassesThat()
        .resideInAnyPackage("org.springframework..", "jakarta..", "java.sql..", "javax.sql..", "com.fasterxml..", "tools.jackson..");

    @ArchTest
    static final ArchRule layersPointInward = layeredArchitecture()
        .consideringOnlyDependenciesInLayers()
        .withOptionalLayers(true)
        .layer("Api").definedBy("..ledger.api..")
        .layer("Application").definedBy("..ledger.application..")
        .layer("Domain").definedBy("..ledger.domain..")
        .layer("Infrastructure").definedBy("..ledger.infrastructure..")
        .whereLayer("Api").mayNotBeAccessedByAnyLayer()
        .whereLayer("Application").mayOnlyBeAccessedByLayers("Api", "Infrastructure")
        .whereLayer("Domain").mayOnlyBeAccessedByLayers("Application", "Api", "Infrastructure")
        .whereLayer("Infrastructure").mayNotBeAccessedByAnyLayer();
}
