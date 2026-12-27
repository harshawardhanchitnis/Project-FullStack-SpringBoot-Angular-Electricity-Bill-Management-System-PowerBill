package com.powerbill;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModule;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.event.TransactionalEventListener;

class ModularityTests {

    @Test
    void modulesHaveNoIllegalDependencies() {
        ApplicationModules modules = ApplicationModules.of(PowerBillApplication.class);
        assertThat(modules.stream()
                .map(ApplicationModule::getIdentifier)
                .map(Object::toString))
                .containsExactlyInAnyOrder(
                        "analytics", "audit", "billing", "common", "consumer", "identity",
                        "metering", "notification", "payment", "support", "tariff");
        modules.verify();
    }

    /**
     * Spring Modulith records each transactional listener's progress in a new transaction. A synchronous listener runs
     * while the publishing request still holds its connection, so that request needs a second one, and as many
     * simultaneous requests as the pool has connections block each other until it times out.
     */
    @Test
    void transactionalEventListenersAreAsynchronous() {
        methods().that().areMetaAnnotatedWith(TransactionalEventListener.class)
                .should().beMetaAnnotatedWith(Async.class)
                .check(new ClassFileImporter().withImportOption(new ImportOption.DoNotIncludeTests())
                        .importPackages("com.powerbill"));
    }
}
