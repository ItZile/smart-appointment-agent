package com.itzile.demo2.infra.mq.mapper;

import com.itzile.demo2.infra.mq.AppointmentEvent;
import org.apache.ibatis.annotations.*;
import java.util.List;

@Mapper
public interface OutboxMapper {
    // 同单较早事件未完成时不越过它，包含需要人工恢复的失败事件。
    @Select("""
            SELECT e.event_id,e.aggregate_id,e.event_type FROM t_outbox_event e
             WHERE e.aggregate_type='APPOINTMENT' AND e.status=0 AND e.next_retry_at<=NOW(3)
               AND NOT EXISTS (SELECT 1 FROM t_outbox_event prev
                    WHERE prev.aggregate_type=e.aggregate_type AND prev.aggregate_id=e.aggregate_id
                      AND prev.id<e.id AND prev.status<>1)
             ORDER BY e.next_retry_at,e.id LIMIT #{limit}
            """)
    List<AppointmentEvent> due(int limit);

    @Update("""
            UPDATE t_outbox_event SET claim_token=#{token},next_retry_at=NOW(3)+INTERVAL 40 SECOND
             WHERE event_id=#{id} AND status=0 AND next_retry_at<=NOW(3)
            """)
    int claim(@Param("id") String id, @Param("token") String token);

    @Update("""
            UPDATE t_outbox_event SET status=1,claim_token=NULL,next_retry_at=NULL,last_error=NULL
             WHERE event_id=#{id} AND status=0 AND claim_token=#{token}
            """)
    int sent(@Param("id") String id, @Param("token") String token);

    @Update("""
            UPDATE t_outbox_event SET status=IF(retry_count>=5,2,0),
                   next_retry_at=IF(retry_count>=5,NULL,TIMESTAMPADD(SECOND,2 << retry_count,NOW(3))),
                   retry_count=retry_count+1, claim_token=NULL, last_error=#{error}
             WHERE event_id=#{id} AND status=0 AND claim_token=#{token}
            """)
    int failed(@Param("id") String id, @Param("token") String token, @Param("error") String error);

    @Select("SELECT status FROM t_outbox_event WHERE event_id=#{id}")
    int status(String id);

    // 通知本身即持久化消费凭证。Broker 可能在生产端写回 status=1 之前就交付消息。
    @Insert("""
            INSERT INTO t_appointment_notice
                (consumer_group,event_id,appointment_no,user_id,event_type,visible)
            SELECT #{group},e.event_id,a.appointment_no,a.user_id,e.event_type,
                   CASE e.event_type
                     WHEN 'HELD' THEN a.status=6 AND a.confirm_deadline>NOW(3)
                     WHEN 'CONFIRMED' THEN a.status=1
                     WHEN 'CANCELLED' THEN a.status=3
                     WHEN 'EXPIRED' THEN a.status=5
                   END
              FROM t_outbox_event e JOIN t_appointment a ON a.appointment_no=e.aggregate_id
             WHERE e.event_id=#{event.eventId} AND e.aggregate_type='APPOINTMENT'
               AND e.aggregate_id=#{event.appointmentNo} AND e.event_type=#{event.eventType}
               AND e.event_type IN ('HELD','CONFIRMED','CANCELLED','EXPIRED')
            ON DUPLICATE KEY UPDATE id=t_appointment_notice.id
            """)
    int saveNotice(@Param("group") String group, @Param("event") AppointmentEvent event);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM t_appointment_notice
             WHERE consumer_group=#{group} AND event_id=#{event.eventId}
               AND appointment_no=#{event.appointmentNo} AND event_type=#{event.eventType})
            """)
    boolean recorded(@Param("group") String group, @Param("event") AppointmentEvent event);

    record Notice(String appointmentNo, String eventType, java.time.LocalDateTime createdAt) {}

    @Select("""
            SELECT n.appointment_no,n.event_type,n.create_time
              FROM t_appointment_notice n JOIN t_appointment a ON a.appointment_no=n.appointment_no
             WHERE n.user_id=#{uid} AND a.user_id=#{uid} AND n.visible=1 AND n.consumer_group=#{group}
               AND ((n.event_type='HELD' AND a.status=6 AND a.confirm_deadline>NOW(3))
                 OR (n.event_type='CONFIRMED' AND a.status=1)
                 OR (n.event_type='CANCELLED' AND a.status=3)
                 OR (n.event_type='EXPIRED' AND a.status=5))
             ORDER BY n.id DESC LIMIT 50
            """)
    List<Notice> recent(@Param("uid") Long uid, @Param("group") String group);
}
