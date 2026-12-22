import io.github.naner4z.noevane.Noevane;
import java.util.UUID;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
public class SpringExample {
    @Bean(destroyMethod = "close")
    Noevane noevane(Environment environment) {
        return new Noevane(environment.getProperty("noevane.port", Integer.class, 4319));
    }

    @Bean
    InvoiceService invoices(Noevane client) {
        return new InvoiceService(client);
    }

    record InvoiceService(Noevane client) {
        String review(String runId) {
            String trace = UUID.randomUUID().toString().replace("-", "");
            var run = client.session(runId, "spring-invoice", trace);
            try (var turn = run.turn("review")) {
                try (var tool = run.tool("fetchInvoice").parent(turn.id())) {
                    tool.resultBytes(128).ok();
                }
                try (var model = run.model("billing").parent(turn.id())) {
                    // Replace these fixture counts with the actual response's usage.
                    model.servedBy("local", "billing-v1").usage(720, 26).cache(500, 0).ok();
                }
                turn.ok();
            }
            return trace;
        }
    }

    public static void main(String[] args) {
        Noevane client;
        String trace;
        try (var context = new AnnotationConfigApplicationContext(SpringExample.class)) {
            client = context.getBean(Noevane.class);
            trace = context.getBean(InvoiceService.class).review("invoice-" + UUID.randomUUID());
        }
        if (client.delivered() != 3 || client.pending() != 0 || client.dropped() != 0) {
            throw new IllegalStateException("Check the local collector");
        }
        System.out.println("noevane trace " + trace);
    }
}
