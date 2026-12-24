package com.cezar.authorizer;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.Set;

@AnalyzeClasses(packages = "com.cezar.authorizer", importOptions = ImportOption.DoNotIncludeTests.class)
class DatabaseClockTest {

    private static final Set<String> CLOCK_TYPES = Set.of(Clock.class.getName(), Instant.class.getName(),
            LocalDateTime.class.getName(), OffsetDateTime.class.getName(), ZonedDateTime.class.getName(),
            System.class.getName());

    /** No behaviour test can see this on one machine; it breaks when the replicas' clocks drift. */
    @ArchTest
    static final ArchRule theDatabaseClockIsTheOnlyClock = noClasses()
            .should().accessTargetWhere(new DescribedPredicate<JavaAccess<?>>("reads the clock of this machine") {
                @Override
                public boolean test(JavaAccess<?> access) {
                    var type = access.getTargetOwner().getName();
                    var name = access.getName();
                    return CLOCK_TYPES.contains(type)
                            && (name.equals("now") || name.equals("currentTimeMillis") || name.startsWith("system"))
                            || type.equals(Date.class.getName()) && name.equals("<init>");
                }
            });
}
