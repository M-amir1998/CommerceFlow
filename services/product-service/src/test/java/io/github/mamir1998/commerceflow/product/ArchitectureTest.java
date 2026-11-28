package io.github.mamir1998.commerceflow.product;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * Keeps the domain model free of framework code: business rules must be testable with plain JUnit
 * and must not change when the web or persistence technology changes.
 */
@AnalyzeClasses(
    packages = "io.github.mamir1998.commerceflow.product",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

  @ArchTest
  static final ArchRule domainDependsOnlyOnTheJdk =
      classes()
          .that()
          .resideInAPackage("..product.domain..")
          .should()
          .onlyDependOnClassesThat()
          .resideInAnyPackage("java..", "..product.domain..");
}
