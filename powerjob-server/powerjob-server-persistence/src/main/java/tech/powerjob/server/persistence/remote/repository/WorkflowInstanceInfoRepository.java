package tech.powerjob.server.persistence.remote.repository;

import tech.powerjob.server.persistence.remote.model.WorkflowInstanceInfoDO;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;

import javax.persistence.LockModeType;
import javax.persistence.QueryHint;
import javax.transaction.Transactional;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * 工作流运行实例数据操作
 *
 * @author tjq
 * @since 2020/5/26
 */
public interface WorkflowInstanceInfoRepository extends JpaRepository<WorkflowInstanceInfoDO, Long> {

    /**
     * 查找对应工作流实例
     * @param wfInstanceId 实例 ID
     * @return 工作流实例
     */
    Optional<WorkflowInstanceInfoDO> findByWfInstanceId(Long wfInstanceId);

    /**
     * 查找并锁定对应工作流实例，锁在事务结束后释放，因此必须在事务中调用
     * 持有锁的 server 停顿或宕机时，锁可能长时间不会释放。worker 等待响应的时间为 5s，因此最多等待 3s，避免占满处理上报的线程
     * @param wfInstanceId 实例 ID
     * @return 工作流实例
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "javax.persistence.query.timeout", value = "3000"))
    Optional<WorkflowInstanceInfoDO> findWithLockByWfInstanceId(Long wfInstanceId);

    /**
     * 删除历史数据，JPA自带的删除居然是根据ID循环删，2000条数据删了几秒，也太拉垮了吧...
     * 结果只能用 int 接收
     * @param time 更新时间阈值
     * @param status 状态列表
     * @return 删除的记录条数
     */
    @Modifying
    @Transactional(rollbackOn = Exception.class)
    @Query(value = "delete from WorkflowInstanceInfoDO where gmtModified < ?1 and status in ?2")
    int deleteAllByGmtModifiedBeforeAndStatusIn(Date time, List<Integer> status);

    /**
     * 统计该工作流下处于对应状态的实例数量
     * @param workflowId 工作流 ID
     * @param status 状态列表
     * @return 更新的记录条数
     */
    int countByWorkflowIdAndStatusIn(Long workflowId, List<Integer> status);

    /**
     * 判断该工作流在指定的触发时间，是否存在处于对应状态的实例
     */
    boolean existsByWorkflowIdAndStatusInAndExpectedTriggerTime(Long workflowId, List<Integer> status, Long expectedTriggerTime);

    /**
     * 加载期望调度时间小于给定阈值的
     * @param appIds 应用 ID 列表
     * @param status 状态
     * @param time 期望调度时间阈值
     * @return 工作流实例列表
     */
    List<WorkflowInstanceInfoDO> findByAppIdInAndStatusAndExpectedTriggerTimeLessThan(List<Long> appIds, int status, long time);

    /**
     * 查询最近没有变化的工作流实例，仅返回 ID，避免一次加载大量的 DAG 和上下文
     * @param appIds 应用 ID 列表
     * @param status 状态
     * @param time 更新时间阈值
     * @return 工作流实例 ID 列表
     */
    @Query(value = "select wfInstanceId from WorkflowInstanceInfoDO where appId in ?1 and status = ?2 and gmtModified < ?3")
    List<Long> selectWfInstanceIdByAppIdInAndStatusAndGmtModifiedBefore(List<Long> appIds, int status, Date time);

    /**
     * 查询一段时间之前处于对应状态的工作流实例
     * @param wfInstanceIds 实例 ID 列表
     * @param status 状态列表
     * @param time 更新时间阈值
     * @return 工作流实例列表
     */
    List<WorkflowInstanceInfoDO> findByWfInstanceIdInAndStatusInAndGmtModifiedBefore(List<Long> wfInstanceIds, List<Integer> status, Date time);
}
