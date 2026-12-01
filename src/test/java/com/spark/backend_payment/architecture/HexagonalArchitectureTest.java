package com.spark.backend_payment.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

class HexagonalArchitectureTest {

        private static final String BASE_PACKAGE = "com.spark.backend_payment";

        private final JavaClasses classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(BASE_PACKAGE);

        // Domain: outer layers / frameworks / HTTP-aware common types

        @Test
        void domainShouldNotDependOnApplicationAdaptorOrConfig() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..domain..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage("..application..", "..adaptor..", "..config..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void domainShouldNotDependOnSpringOrJpa() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..domain..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage(
                                        "org.springframework..",
                                        "jakarta.persistence..",
                                        "javax.persistence..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void domainShouldNotDependOnWebOrHttpTechnologies() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..domain..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage(
                                        "org.springframework.web..",
                                        "org.springframework.http..",
                                        "jakarta.servlet..",
                                        "javax.servlet..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void domainShouldNotDependOnHttpAwareCommonErrorOrResponse() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..domain..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage("..common.error..", "..common.response..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        // Application: adapters and technology implementations

        @Test
        void applicationShouldNotDependOnAdaptor() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..application..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAPackage("..adaptor..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void applicationShouldNotDependOnJpaEntityOrSpringDataRepository() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..application..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage(
                                        "..adaptor.out.mysql.entity..",
                                        "..adaptor.out.mysql.repository..",
                                        "org.springframework.data..",
                                        "jakarta.persistence..",
                                        "javax.persistence..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void applicationShouldNotDependOnWebRequestOrResponse() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..application..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage(
                                        "..adaptor.in.web.request..", "..adaptor.in.web.response..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void applicationShouldNotDependOnExternalTechnologyImplementations() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..application..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage(
                                        "..adaptor.out.pg..",
                                        "..adaptor.out.feign..",
                                        "org.springframework.cloud.openfeign..",
                                        "feign..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        // Adaptor: inbound/outbound isolation and controller boundaries

        @Test
        void inboundAdaptorShouldNotDependOnOutboundAdaptor() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..adaptor.in..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAPackage("..adaptor.out..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void outboundAdaptorShouldNotDependOnInboundAdaptor() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..adaptor.out..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAPackage("..adaptor.in..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void controllerShouldNotDependOnApplicationServicesDirectly() {
                // 비즈니스 호출은 application.port.in(UseCase)을 통해 수행한다.
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..adaptor.in.web.controller..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAPackage("..application.service..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void controllerShouldNotDependOnRepositoryOrOutboundImplementations() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..adaptor.in.web.controller..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage(
                                        "..adaptor.out..",
                                        "..application.port.out..",
                                        "org.springframework.data..",
                                        "jakarta.persistence..",
                                        "javax.persistence..")
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        // Shared: cycles and common package bypass

        @Test
        void hexagonalLayersShouldBeFreeOfCycles() {
                // TODO: domain/application/adaptor 구현 후 allowEmptyShould(true) 제거
                ArchRule rule = slices()
                        .matching("com.spark.backend_payment.(domain|application|adaptor)..")
                        .should()
                        .beFreeOfCycles()
                        .allowEmptyShould(true);

                rule.check(classes);
        }

        @Test
        void commonShouldNotDependOnHexagonalLayers() {
                ArchRule rule = noClasses()
                        .that()
                        .resideInAPackage("..common..")
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage("..domain..", "..application..", "..adaptor..");

                rule.check(classes);
        }
}
