package org.kendar.llm.harness;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.base.DescribedPredicate;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * The domain modules (jllm-harness-*, jllm-mcp*, jllm-restapi) never depend on the assembly module jllm-harness
 * (settings, commands, plugin host, assemblers, identity): that would be a cycle between modules.
 */
class ModuleLayeringTest {

    private static String path(JavaClass c) {
        return c.getSource().map(s -> s.getUri().toString().replace('\\', '/')).orElse("");
    }

    @Test
    void domainModulesDoNotDependOnTheAssemblyModule() {
        JavaClasses classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("org.kendar.llm.harness");
        DescribedPredicate<JavaClass> lower = new DescribedPredicate<>("in a domain module") {
            @Override
            public boolean test(JavaClass c) {
                return path(c).matches(".*/jllm-(harness-|mcp|restapi)[^/]*/.*");
            }
        };
        DescribedPredicate<JavaClass> assembly = new DescribedPredicate<>("in the jllm-harness module") {
            @Override
            public boolean test(JavaClass c) {
                return path(c).matches(".*/jllm-harness/(target/classes|[^/]*\\.jar).*");
            }
        };
        noClasses().that(lower).should().dependOnClassesThat(assembly).check(classes);
    }
}
