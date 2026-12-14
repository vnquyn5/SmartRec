package com.example.smartreccli;

import com.example.smartrec.config.MinioConfig;
import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.service.storage.MediaMigration;
import com.example.smartrec.service.storage.MediaMigration.Operation;
import com.example.smartrec.service.storage.MediaMigration.Scope;
import com.example.smartrec.service.storage.MinioSourceStorage;
import com.example.smartrec.service.storage.StorageLocations;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

public final class MediaMigrationCommand {
    private MediaMigrationCommand() {}

    public static int run(String[] args) {
        final Command command;
        try {
            command = Command.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("Usage: --media-migration <inventory|copy|verify|activate|rollback|report>"
                    + " <run-uuid> <workspace-uuid> <target-alias> <all|media-uuid[,media-uuid...]>"
                    + " [--confirm-sandbox-ready for activate or rollback]");
            return 2;
        }
        try (var context = new SpringApplicationBuilder(CliConfiguration.class).web(WebApplicationType.NONE)
                .logStartupInfo(false)
                .initializers(application -> application.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("mediaMigrationIsolation", Map.of(
                                "spring.jpa.hibernate.ddl-auto", "none",
                                "spring.sql.init.mode", "never",
                                "spring.main.banner-mode", "off",
                                "logging.level.root", "OFF"))))
                .run()) {
            var service = context.getBean(MediaMigration.class);
            var report = service.execute(command.operation(), command.scope(), command.sandboxReady());
            System.out.println(new ObjectMapper().findAndRegisterModules()
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).writeValueAsString(report));
            boolean incompleteCutover = (command.operation() == Operation.ACTIVATE && report.activated() != report.total())
                    || (command.operation() == Operation.ROLLBACK && report.activated() != 0);
            return report.errors() == 0 && !incompleteCutover ? 0 : 1;
        } catch (Exception e) {
            // Provider and JDBC exceptions can contain endpoint or authentication details.
            System.err.println("Migration operation halted. Check the journal, scope and approved storage configuration.");
            return 1;
        }
    }

    record Command(Operation operation, Scope scope, boolean sandboxReady) {
        static Command parse(String[] args) {
            if (args.length < 6 || args.length > 7) {
                throw new IllegalArgumentException();
            }
            Operation operation = Operation.valueOf(args[1].toUpperCase(Locale.ROOT));
            boolean ready = args.length == 7 && "--confirm-sandbox-ready".equals(args[6]);
            if ((args.length == 7 && !ready) || (ready && operation != Operation.ACTIVATE && operation != Operation.ROLLBACK)) {
                throw new IllegalArgumentException();
            }
            Set<UUID> media = new HashSet<>();
            if (!"all".equals(args[5])) {
                Arrays.stream(args[5].split(",", -1)).map(UUID::fromString).forEach(media::add);
            }
            return new Command(operation, new Scope(UUID.fromString(args[2]), UUID.fromString(args[3]), media, args[4]), ready);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            TransactionAutoConfiguration.class})
    @EntityScan(basePackageClasses = MediaFile.class)
    @EnableJpaRepositories(basePackageClasses = MediaFileRepository.class)
    @Import({MinioConfig.class, MinioSourceStorage.class, StorageLocations.class, MediaMigration.class})
    static class CliConfiguration {}
}
