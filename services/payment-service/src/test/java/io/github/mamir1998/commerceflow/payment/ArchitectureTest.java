package io.github.mamir1998.commerceflow.payment;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * Layering rules (see docs/architecture/overview.md):
 *
 * <pre>
 *   adapter.in.web  ──►  application  ──►  domain
 *   adapter.out.*   ──►  application (implements its ports)
 * </pre>
 *
 * The domain is framework-free, the application layer does not know which adapters exist, and
 * adapters do not call each other.
 */
@AnalyzeClasses(
    packages = "io.github.mamir1998.commerceflow.payment",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

  @ArchTest
  static final ArchRule domainDependsOnlyOnTheJdk =
      classes()
          .that()
          .resideInAPackage("..payment.domain..")
          .should()
          .onlyDependOnClassesThat()
          .resideInAnyPackage("java..", "..payment.domain..");

  @ArchTest
  static final ArchRule applicationDoesNotDependOnAdapters =
      noClasses()
          .that()
          .resideInAPackage("..payment.application..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("..payment.adapter..");

  @ArchTest
  static final ArchRule applicationDoesNotUseWebOrJpa =
      noClasses()
          .that()
          .resideInAPackage("..payment.application..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "org.springframework.web..", "jakarta.persistence..", "org.hibernate..");

  @ArchTest
  static final ArchRule webAdapterDoesNotTouchPersistence =
      noClasses()
          .that()
          .resideInAPackage("..adapter.in..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("..adapter.out..");
}
