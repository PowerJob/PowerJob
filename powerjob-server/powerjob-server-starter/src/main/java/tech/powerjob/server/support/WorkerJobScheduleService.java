package tech.powerjob.server.support;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import javax.annotation.Resource;

import org.apache.commons.lang3.tuple.MutablePair;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import lombok.extern.slf4j.Slf4j;
import tech.powerjob.common.response.JobInfoDTO;
import tech.powerjob.server.core.service.JobService;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.remote.worker.ClusterStatusHolder;
import tech.powerjob.server.remote.worker.WorkerClusterQueryService;
import tech.powerjob.server.web.response.WorkerStatusVO;

/**
 * @项目		powerjob-server-starter
 * @描述		定期检查APP的Worker集群状态，更新任务状态
 * @author	ZhangYi
 * @时间		2026年8月24日 10:58:43
 * @since	1.0.0
 * @JDK		1.8+
 */
@Slf4j
@Component
public class WorkerJobScheduleService {
	@Resource
	private WorkerClusterQueryService workerClusterQueryService;
	@Resource
	private JobService jobService;
	// 记录每个APP的Worker状态，key为appId，value为WorkerStatusVO
	private static final Map<Long, WorkerStatusVO> APPID_STATUS = Maps.newConcurrentMap();
	private static final AtomicLong counter = new AtomicLong(0);
	@Scheduled(fixedDelay = 10 * 1000)
	public void checkWorkerJobStatus() {
		long timestamp = Clock.systemUTC().millis();
		if(counter.get()==0||timestamp-counter.get()>=1*60*1000) {
			counter.set(timestamp);
			System.out.println("===================Job-Check======[start]===================");
		}
		Set<Long> appIds = Sets.newHashSet();
		Map<Long, ClusterStatusHolder> apps = workerClusterQueryService.getAppId2ClusterStatus();
		for (Map.Entry<Long, ClusterStatusHolder> entry : apps.entrySet()) {
			Long appId = entry.getKey();
			ClusterStatusHolder clusterStatusHolder = entry.getValue();
			int status = APPID_STATUS.get(appId) != null ? APPID_STATUS.get(appId).getStatus() : 9999;
			clusterStatusHolder.getAllWorkers().values().stream().map(WorkerStatusVO::new).forEach(workerInfo -> {
				// 这里可以根据实际需求检查每个Worker的状态，并更新任务状态
				if (workerInfo.getStatus() != status) {
					log.info("==Worker {} for appId {} status changed from {} to {},active: {}", workerInfo.getAddress(), appId, status, workerInfo.getStatus(), workerInfo.getLastActiveTime());
				}
				
				if (workerInfo.getStatus() == 1||workerInfo.getStatus() == 2) {// 1~健康状态|2~一般状态,3~糟糕状态|9999~非在线机器
					APPID_STATUS.put(appId, workerInfo);
					appIds.add(appId);
				}
			});
		}
		if (!appIds.isEmpty()) {
			Set<Long> jobIds = Sets.newHashSet();
			List<JobInfoDTO> jobs = jobService.fetchAllJob(Lists.newArrayList(appIds),Lists.newArrayList(new Integer[]{2}));
			for (JobInfoDTO job : jobs) {
				//1 正常运行，2 停止（不再调度）
				log.info("==Job {}/{} for appId {} status: {}, Worker {} is active:{}", job.getId(),job.getJobName(), job.getAppId(), job.getStatus()==1?"ENABLE":"DISABLE", APPID_STATUS.get(job.getAppId()).getAddress(), APPID_STATUS.get(job.getAppId()).getLastActiveTime());
				jobIds.add(job.getId());
			}
			// 记录每个任务实例的状态，key为jobId，value:状态、instanceId
			Map<Long, MutablePair<Integer,Long>> statusOfJob = Maps.newHashMap();
			List<InstanceInfoDO> instances = jobService.fetchAllInstance(Lists.newArrayList(appIds),Lists.newArrayList(new Integer[]{1,2,3,4}));
			for (InstanceInfoDO instance : instances) {
				Long instanceId = instance.getId();
				Long jobId = instance.getJobId();
				//1:等待派发,2:等待Worker接收,3:运行中,4:失败,5:成功,9:取消,10:手动停止
				Integer status = instance.getStatus();
				if(status != 4) {
					if(status==3&&jobIds.contains(jobId)) {// 任务实例需要调度，而任务状态已停用，则需要将任务状态启用
						jobService.enableJob(jobId);
						log.info("==Job {} for appId {} status: {} → ENABLE,Instance {} , Worker {} is active:{}", jobId, instance.getAppId(), status, instanceId, APPID_STATUS.get(instance.getAppId()).getAddress(), APPID_STATUS.get(instance.getAppId()).getLastActiveTime());
					}
					if(statusOfJob.containsKey(jobId)&&statusOfJob.get(jobId).getLeft() == 4) {// 如果已经有失败的实例且实例状态发生改变，则删除已有实例
						jobService.deleteInstance(statusOfJob.get(jobId).getRight());
						log.info("==Job {} for appId {} status: {} → {}, Instance {} , delete old instance {}", jobId,instance.getAppId(), statusOfJob.get(jobId).getLeft(), status, instanceId,statusOfJob.get(jobId).getRight());
					}
					statusOfJob.put(jobId, MutablePair.of(status, instanceId));
				}else {
					if(!statusOfJob.containsKey(jobId)) {
						statusOfJob.put(jobId, MutablePair.of(status, instanceId));
					}else {//删除重复已失败的实例
						jobService.deleteInstance(instanceId);
						log.info("==Job {} for appId {} status: {} , delete instance {}", jobId,instance.getAppId(), status, instanceId);
					}
				}
			}
		}
		if(timestamp-counter.get()==0) {
			System.out.println("===================Job-Check======[end]===================");
		}
	}
}