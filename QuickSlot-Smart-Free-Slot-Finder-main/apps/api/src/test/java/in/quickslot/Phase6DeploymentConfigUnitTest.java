package in.quickslot;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

class Phase6DeploymentConfigUnitTest {

  @Configuration
  @EnableConfigurationProperties
  static class EmptyConfig {}

  private static void loadYaml(
      org.springframework.context.ConfigurableApplicationContext ctx, String path) {
    try {
      var loader = new YamlPropertySourceLoader();
      for (PropertySource<?> ps : loader.load(path, new ClassPathResource(path))) {
        ctx.getEnvironment().getPropertySources().addLast(ps);
      }
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void productionProfileFailsFastWhenDatabasePasswordMissingOrEmpty() {
    var missingRunner =
        new ApplicationContextRunner()
            .withUserConfiguration(QuickSlotApplication.ProductionDatabasePasswordCheck.class)
            .withInitializer(
                ctx -> {
                  ctx.getEnvironment().setActiveProfiles("production");
                  loadYaml(ctx, "application-production.yml");
                  loadYaml(ctx, "application.yml");
                });

    missingRunner.run(
        context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .isInstanceOf(org.springframework.util.PlaceholderResolutionException.class)
              .hasMessageContaining("DATABASE_PASSWORD");
        });

    var emptyRunner =
        new ApplicationContextRunner()
            .withUserConfiguration(QuickSlotApplication.ProductionDatabasePasswordCheck.class)
            .withPropertyValues("DATABASE_PASSWORD=")
            .withInitializer(
                ctx -> {
                  ctx.getEnvironment().setActiveProfiles("production");
                  loadYaml(ctx, "application-production.yml");
                  loadYaml(ctx, "application.yml");
                });

    emptyRunner.run(
        context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .isInstanceOf(IllegalStateException.class)
              .hasMessageContaining("DATABASE_PASSWORD must be set and non-empty");
        });
  }

  @Test
  void productionProfileSucceedsWithDatabasePasswordAndDefaultPort8081() {
    var runner =
        new ApplicationContextRunner()
            .withUserConfiguration(
                EmptyConfig.class, QuickSlotApplication.ProductionDatabasePasswordCheck.class)
            .withPropertyValues("DATABASE_PASSWORD=test-nonprod-placeholder")
            .withInitializer(
                ctx -> {
                  ctx.getEnvironment().setActiveProfiles("production");
                  loadYaml(ctx, "application-production.yml");
                  loadYaml(ctx, "application.yml");
                });

    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getEnvironment().getProperty("server.port")).isEqualTo("8081");
          assertThat(context.getEnvironment().getProperty("spring.datasource.password"))
              .isEqualTo("test-nonprod-placeholder");
        });
  }

  @Test
  void defaultProfileRetainsLocalDevelopmentFallback() {
    var runner =
        new ApplicationContextRunner()
            .withUserConfiguration(
                EmptyConfig.class, QuickSlotApplication.ProductionDatabasePasswordCheck.class)
            .withInitializer(ctx -> loadYaml(ctx, "application.yml"));

    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getEnvironment().getProperty("server.port")).isEqualTo("8081");
          assertThat(context.getEnvironment().getProperty("spring.datasource.password"))
              .isEqualTo("quickslot");
        });
  }
}
