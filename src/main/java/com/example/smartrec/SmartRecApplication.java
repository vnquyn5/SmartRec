package com.example.smartrec;

import com.example.smartreccli.MediaMigrationCommand;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@ConfigurationPropertiesScan
@SpringBootApplication
@EnableScheduling
public class SmartRecApplication {

    public static void main(String[] args) {
        if (args.length > 0 && "--media-migration".equals(args[0])) {
            System.exit(MediaMigrationCommand.run(args));
            return;
        }
        SpringApplication.run(SmartRecApplication.class, args);
    }

}
