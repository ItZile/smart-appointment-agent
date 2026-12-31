import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import java.io.PrintWriter;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/** 完整回归需要四个空测试库及专用 Redis。任一测试被跳过也视为本轮未完成。 */
public class FinalChecks {
    public static void main(String[] args) throws Exception {
        for (String name : new String[]{"DEMO2_TEST_PORT","DEMO2_TEST_PASSWORD",
                "DEMO2_TEST_REDIS_PORT","DEMO2_TEST_REDIS_PASSWORD"}) {
            if (System.getenv(name) == null || System.getenv(name).isBlank())
                throw new IllegalStateException("Missing " + name);
        }
        var request = LauncherDiscoveryRequestBuilder.request().selectors(
                selectClass("com.itzile.demo2.agent.service.AgentChatIsolationTest"),
                selectClass("com.itzile.demo2.booking.domain.AppointmentStatusTest"),
                selectClass("com.itzile.demo2.booking.service.BookingTransactionsTest")).build();
        var summary = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, summary);
        var result = summary.getSummary();
        result.printFailuresTo(new PrintWriter(System.err, true));
        if (result.getTotalFailureCount() != 0 || result.getTestsSucceededCount() < 10
                || result.getTestsSucceededCount() != result.getTestsFoundCount())
            throw new AssertionError("Incomplete JUnit run");
        System.out.println("CHECK junit=" + result.getTestsSucceededCount() + " skipped=0 PASS");
    }
}
