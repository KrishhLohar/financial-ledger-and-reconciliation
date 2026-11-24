package portfolio.ledger;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@ConditionalOnWebApplication
class LedgerSecurity {
    @Bean
    UserDetailsService users(@Value("${LEDGER_OPERATOR_PASSWORD}") String operator,
                             @Value("${LEDGER_AUDITOR_PASSWORD}") String auditor) {
        if (operator.length() < 12 || auditor.length() < 12 || operator.equals(auditor)) {
            throw new IllegalArgumentException("Configure different operator and auditor passwords of at least 12 characters.");
        }
        var encoder = new BCryptPasswordEncoder();
        return new InMemoryUserDetailsManager(
            User.withUsername("operator").password("{bcrypt}" + encoder.encode(operator)).roles("OPERATOR").build(),
            User.withUsername("auditor").password("{bcrypt}" + encoder.encode(auditor)).roles("AUDITOR").build()
        );
    }

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(rules -> rules
                .requestMatchers("/health", "/error").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/**").hasRole("OPERATOR")
                .anyRequest().hasAnyRole("OPERATOR", "AUDITOR"))
            .formLogin(Customizer.withDefaults())
            .logout(Customizer.withDefaults())
            .build();
    }
}
