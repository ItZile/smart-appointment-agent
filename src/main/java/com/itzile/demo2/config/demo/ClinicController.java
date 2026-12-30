package com.itzile.demo2.config.demo;

import com.itzile.demo2.booking.dto.AppointmentDetail;
import com.itzile.demo2.booking.mapper.ScheduleMapper;
import com.itzile.demo2.booking.service.impl.BookingTransactions;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.R;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.infra.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.view.RedirectView;

import java.time.LocalDate;
import java.util.List;

/** 仅本机演示环境提供就诊页面。写操作仍由预约和 Agent 接口处理。 */
@Profile("demo")
@RestController
@RequiredArgsConstructor
public class ClinicController implements WebMvcConfigurer {
    private final ScheduleMapper schedules;
    private final BookingTransactions bookings;

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/clinic/**").addResourceLocations("classpath:/clinic/");
    }

    @GetMapping("/")
    public RedirectView home() {
        return new RedirectView("/clinic/index.html", true);
    }

    @GetMapping("/api/clinic/doctors")
    public R<List<ScheduleMapper.ClinicRow>> doctors(@RequestParam LocalDate date) {
        return R.ok(schedules.clinic(date));
    }

    @GetMapping("/api/clinic/appointments")
    public R<List<AppointmentDetail>> appointments() {
        var user = UserContext.get();
        if (user == null || user.userId() == null) throw new BizException(ResultCode.UNAUTHORIZED);
        return R.ok(bookings.recent(user.userId()));
    }
}
