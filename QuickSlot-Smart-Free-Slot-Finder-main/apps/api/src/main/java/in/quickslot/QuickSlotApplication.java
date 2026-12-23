package in.quickslot;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@SpringBootApplication
public class QuickSlotApplication {
  public static void main(String[] args) {
    SpringApplication.run(QuickSlotApplication.class, args);
  }

  @Configuration
  @Profile("production")
  static class ProductionDatabasePasswordCheck
      implements BeanFactoryPostProcessor, EnvironmentAware {
    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
      this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
      String password = environment.getProperty("spring.datasource.password");
      if (password == null || password.isBlank() || "${DATABASE_PASSWORD}".equals(password)) {
        throw new IllegalStateException(
            "DATABASE_PASSWORD must be set and non-empty in production profile.");
      }
    }
  }
}
