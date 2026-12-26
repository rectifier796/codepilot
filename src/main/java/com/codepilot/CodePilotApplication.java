package com.codepilot;

import com.codepilot.github.GitHubAppProperties;
import com.codepilot.observability.LangfuseProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({GitHubAppProperties.class, LangfuseProperties.class})
public class CodePilotApplication {

	public static void main(String[] args) {
		SpringApplication.run(CodePilotApplication.class, args);
	}

}
