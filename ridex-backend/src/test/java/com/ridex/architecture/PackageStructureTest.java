package com.ridex.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

// The layout is only a convention until something fails the build over it.
class PackageStructureTest {

    private static final JavaClasses CLASSES = new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages("com.ridex");

    @Test
    void layersOnlyCallDownwards() {
        // A controller talks to services; only services and scheduled jobs touch repositories.
        layeredArchitecture().consideringOnlyDependenciesInLayers()
            .layer("Controller").definedBy("..controller..")
            .layer("Service").definedBy("..service..")
            .layer("Scheduler").definedBy("..scheduler..")
            .layer("Repository").definedBy("..repository..")
            .whereLayer("Controller").mayNotBeAccessedByAnyLayer()
            .whereLayer("Service").mayOnlyBeAccessedByLayers("Controller", "Service", "Scheduler")
            .whereLayer("Scheduler").mayOnlyBeAccessedByLayers("Service")
            .whereLayer("Repository").mayOnlyBeAccessedByLayers("Service", "Scheduler")
            .check(CLASSES);
    }

    @Test
    void entitiesEnumsAndModelsDoNotDependOnSpring() {
        // Fare maths and state machines must be testable without booting a context.
        noClasses().that().resideInAnyPackage("..entity..", "..enums..", "..model..")
            .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "jakarta.servlet..")
            .check(CLASSES);
    }

    @Test
    void controllersNeverUseRepositoriesDirectly() {
        noClasses().that().resideInAPackage("..controller..")
            .should().dependOnClassesThat().resideInAPackage("..repository..")
            .check(CLASSES);
    }
}
