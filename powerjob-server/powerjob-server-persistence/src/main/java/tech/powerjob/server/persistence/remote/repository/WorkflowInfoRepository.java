package tech.powerjob.server.persistence.remote.repository;

import tech.powerjob.server.persistence.remote.model.WorkflowInfoDO;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import javax.transaction.Transactional;
import java.util.Date;
import java.util.List;

/**
 * DAG 工作流 数据操作层
 *
 * @author tjq
 * @since 2020/5/26
 */
public interface WorkflowInfoRepository extends JpaRepository<WorkflowInfoDO, Long> {


    List<WorkflowInfoDO> findByAppIdInAndStatusAndTimeExpressionTypeAndNextTriggerTimeLessThanEqual(List<Long> appIds, int status, int timeExpressionType, long time);

    /**
     * 推进下次触发时间（PowerScheduleService专用），仅当工作流的状态和触发时间都没有变化时生效
     *
     * @param id              工作流 ID
     * @param triggerTime     本次触发时间
     * @param nextTriggerTime 下次触发时间
     * @param oldStatus       旧状态
     * @param status          新状态
     * @param modifyTime      更新时间
     * @return 更新记录数量
     */
    @Transactional(rollbackOn = Exception.class)
    @Modifying
    @Query(value = "update WorkflowInfoDO set nextTriggerTime = :nextTriggerTime, status = :status, gmtModified = :modifyTime where id = :id and status = :oldStatus and nextTriggerTime = :triggerTime")
    int updateNextTriggerTime(@Param("id") long id, @Param("triggerTime") long triggerTime, @Param("nextTriggerTime") long nextTriggerTime, @Param("oldStatus") int oldStatus, @Param("status") int status, @Param("modifyTime") Date modifyTime);

    /**
     * 查询指定 APP 下所有的工作流信息
     *
     * @param appId APP ID
     * @return 该 APP 下的所有工作流信息
     */
    List<WorkflowInfoDO> findByAppId(Long appId);

    /**
     * 对外查询（list）三兄弟
     */
    Page<WorkflowInfoDO> findByAppIdAndStatusNot(Long appId, int nStatus, Pageable pageable);

    Page<WorkflowInfoDO> findByIdAndStatusNot(Long id, int nStatus, Pageable pageable);

    Page<WorkflowInfoDO> findByAppIdAndStatusNotAndWfNameLike(Long appId, int nStatus, String condition, Pageable pageable);
}
