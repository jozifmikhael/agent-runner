package dev.agentrunner.controlplane;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

import dev.agentrunner.controlplane.auth.AuthProperties;
import dev.agentrunner.controlplane.run.config.ClaimProperties;
import dev.agentrunner.controlplane.run.config.GateProperties;
import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.config.QueueProperties;
import dev.agentrunner.controlplane.run.config.StreamProperties;
import dev.agentrunner.controlplane.shared.web.config.CorsProperties;

@SpringBootApplication
@EnableConfigurationProperties({ LeaseProperties.class, ClaimProperties.class,
        QueueProperties.class, GateProperties.class, StreamProperties.class,
        CorsProperties.class, AuthProperties.class })
@EnableScheduling
public class ControlplaneApplication {

	public static void main(String[] args) {
		SpringApplication.run(ControlplaneApplication.class, args);
	}

}
