import com.itzile.demo2.agent.dto.MakeAppointmentCommand;
import com.itzile.demo2.agent.support.TimeExpressionParser;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

/**
 * ============================================================================
 *  Agent 层参数防御实测
 * ============================================================================
 *  验证两件"看起来对、实际可能不生效"的事：
 *    ① TimeExpressionParser 能否把自然语言时间正确转成日期
 *    ② record 上的 jakarta.validation 注解，Hibernate Validator 到底能不能读到
 *       —— 这个必须实测：注解若没传播到字段，校验会静默通过，参数防御形同虚设
 *
 *  运行（classpath 需含 target/classes 与校验相关 jar）：
 *    java -cp ".;target/classes;jakarta.validation-api.jar;hibernate-validator.jar;
 *               classmate.jar;jboss-logging.jar;jakarta.el.jar" AgentToolArgsCheck
 * ============================================================================
 */
public class AgentToolArgsCheck {

    static int pass = 0, fail = 0;
    static final LocalDate TODAY = LocalDate.of(2026, 10, 15);

    public static void main(String[] args) {
        System.out.println(">> 固定今天 = " + TODAY + "（" + TODAY.getDayOfWeek() + "）");

        parserCases();
        validatorCases();

        System.out.println("\n== 结果：通过 " + pass + "，失败 " + fail + " ==");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ======================= ① 时间解析 =======================
    static void parserCases() {
        System.out.println("\n===== ① 自然语言时间解析 =====");

        expectDate("今天", TODAY, 0);
        expectDate("今天上午", TODAY, 1);
        expectDate("明天上午", TODAY.plusDays(1), 1);
        expectDate("明天下午", TODAY.plusDays(1), 2);
        expectDate("后天晚上", TODAY.plusDays(2), 3);
        expectDate("2026-11-05", LocalDate.of(2026, 11, 5), 0);
        expectDate("11月5日", LocalDate.of(2026, 11, 5), 0);
        expectDate("11月5号上午", LocalDate.of(2026, 11, 5), 1);

        // ---- 必须"宁可反问，不可猜"的输入 ----
        System.out.println("   -- 以下应返回 null（交给模型追问用户）--");
        expectNull("随便哪天");
        expectNull("");
        expectNull(null);
        expectNull("2020-01-01");          // 过去
        expectNull("2027-03-01");          // 超出 30 天窗口
        expectNull("3月1日");              // 今年已过 → 视为明年 → 仍超窗口
        expectNull("下周");                // 缺星期几

        // ---- 星期表达式用"性质"断言，避免和实现里的算法重复 ----
        System.out.println("   -- 星期表达式（性质断言）--");
        TimeExpressionParser.Parsed wed = TimeExpressionParser.parse("周三", TODAY);
        check("「周三」解析成功", wed != null);
        if (wed != null) {
            check("「周三」结果是周三", wed.date().getDayOfWeek() == DayOfWeek.WEDNESDAY);
            check("「周三」落在今天起 0~6 天内",
                    !wed.date().isBefore(TODAY) && !wed.date().isAfter(TODAY.plusDays(6)));
        }

        // ★ 这里我第一版断言写错了，留作教训：
        //   今天是周四（10-15），"下周三"只差 6 天，不是 7 天。
        //   我把"7~13 天后"当成性质，结果把正确的实现判成了失败。
        //   正确定义：下一周（ISO 周）里的那个周三 = (今天+7) 所在周的周三。
        LocalDate expectedNextWed = TODAY.plusWeeks(1).with(DayOfWeek.WEDNESDAY);
        TimeExpressionParser.Parsed nextWed = TimeExpressionParser.parse("下周三", TODAY);
        check("「下周三」解析成功", nextWed != null);
        if (nextWed != null) {
            check("「下周三」= " + expectedNextWed + "（实际 " + nextWed.date() + "）",
                    nextWed.date().equals(expectedNextWed));
        }

        // 今天是周四，那"本周三"已经过去了 → 必须拒绝，而不是返回过去的日期
        TimeExpressionParser.Parsed thisWed = TimeExpressionParser.parse("本周三", TODAY);
        check("「本周三」（已过去）被拒绝或返回不早于今天",
                thisWed == null || !thisWed.date().isBefore(TODAY));
    }

    // ======================= ② Hibernate Validator =======================
    static void validatorCases() {
        System.out.println("\n===== ② record 上的校验注解是否生效 =====");

        // ★ 这里踩过一个坑，记录一下：
        //   @FutureOrPresent 用的是**真实系统时钟**，不受本测试固定的 TODAY 影响。
        //   我第一版用 TODAY.plusDays(1) 当"明天"，结果被判成"过去日期"——
        //   因为脚本实际运行当天已经是 2026-10-18，而固定 TODAY 是 10-15。
        //   若要固定时钟做单测，需要给 ValidatorFactory 配 ClockProvider。
        LocalDate realToday = LocalDate.now();
        System.out.println("   校验用例使用真实今天 = " + realToday);

        ValidatorFactory factory = Validation.buildDefaultValidatorFactory();
        Validator validator = factory.getValidator();

        // 合法参数：必须 0 违规，否则说明约束写错了（比如 @FutureOrPresent 把今天也拒了）
        Set<ConstraintViolation<MakeAppointmentCommand>> ok = validator.validate(
                new MakeAppointmentCommand("骨科", "李四", realToday.plusDays(1), 1));
        check("合法参数校验通过（违规数=0，实际=" + ok.size() + "）", ok.isEmpty());
        report(ok);

        // 空科室名：若注解没传播到字段，这里会返回 0 → 参数防御失效
        Set<ConstraintViolation<MakeAppointmentCommand>> blankDept = validator.validate(
                new MakeAppointmentCommand("   ", "李四", realToday.plusDays(1), 1));
        check("空科室名被拦截（违规数=" + blankDept.size() + "）", !blankDept.isEmpty());
        report(blankDept);

        // 过去日期
        Set<ConstraintViolation<MakeAppointmentCommand>> past = validator.validate(
                new MakeAppointmentCommand("骨科", "李四", realToday.minusDays(3), 1));
        check("过去日期被拦截（违规数=" + past.size() + "）", !past.isEmpty());
        report(past);

        // 非法时段
        Set<ConstraintViolation<MakeAppointmentCommand>> badPeriod = validator.validate(
                new MakeAppointmentCommand("骨科", "李四", realToday.plusDays(1), 9));
        check("非法时段被拦截（违规数=" + badPeriod.size() + "）", !badPeriod.isEmpty());
        report(badPeriod);

        // 空日期
        Set<ConstraintViolation<MakeAppointmentCommand>> nullDate = validator.validate(
                new MakeAppointmentCommand("骨科", "李四", null, 1));
        check("空日期被拦截（违规数=" + nullDate.size() + "）", !nullDate.isEmpty());
        report(nullDate);

        factory.close();
    }

    // ======================= 工具 =======================
    static void expectDate(String input, LocalDate expectedDate, int expectedPeriod) {
        TimeExpressionParser.Parsed p;
        try {
            p = TimeExpressionParser.parse(input, TODAY);
        } catch (Exception e) {
            fail++;
            System.out.println("   [失败] \"" + input + "\" 抛异常: " + e);
            return;
        }
        if (p == null) {
            fail++;
            System.out.println("   [失败] \"" + input + "\" 应为 " + expectedDate + "，实际 null");
            return;
        }
        boolean ok = p.date().equals(expectedDate) && p.period() == expectedPeriod;
        if (ok) {
            pass++;
            System.out.println("   [通过] \"" + input + "\" → " + p.date() + " 时段=" + p.period());
        } else {
            fail++;
            System.out.println("   [失败] \"" + input + "\" → " + p.date() + " 时段=" + p.period()
                    + "，期望 " + expectedDate + " 时段=" + expectedPeriod);
        }
    }

    static void expectNull(String input) {
        TimeExpressionParser.Parsed p;
        try {
            p = TimeExpressionParser.parse(input, TODAY);
        } catch (Exception e) {
            fail++;
            System.out.println("   [失败] \"" + input + "\" 抛异常（应返回 null）: " + e);
            return;
        }
        boolean ok = (p == null);
        if (ok) {
            pass++;
            System.out.println("   [通过] \"" + input + "\" → null（正确拒绝）");
        } else {
            fail++;
            System.out.println("   [失败] \"" + input + "\" → " + p.date() + "（应拒绝）");
        }
    }

    static void report(Set<? extends ConstraintViolation<?>> violations) {
        for (ConstraintViolation<?> v : violations) {
            System.out.println("          · " + v.getPropertyPath() + " : " + v.getMessage());
        }
    }

    static void check(String label, boolean ok) {
        if (ok) { pass++; System.out.println("   [通过] " + label); }
        else { fail++; System.out.println("   [失败] " + label); }
    }
}
