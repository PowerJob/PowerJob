#!/bin/bash
export BUILD_ID=powerjob_`date "+%s%3N"`
path="${BASH_SOURCE-$0}"
path="$(dirname "${path}")"
path="$(cd "${path}";pwd)"
base=${path}/..
BASE_PATH="$(cd "${base}";pwd)"
BASE_BIN=${BASE_PATH}/bin

APP_BOOT=powerjob-server-starter

case "`uname`" in
    Linux)
		linux=true
		;;
	*)
		linux=false
		;;
esac

function localIP() {
    case "`uname -v`" in
        *Darwin*)
         server_ip=`echo "show State:/Network/Global/IPv4" | scutil | grep PrimaryInterface | awk '{print $3}' | xargs ifconfig | grep inet | grep -v inet6 | awk '{print $2}'`
         ;;
        *Ubuntu*)
        server_ip=`ip addr|grep inet|grep -v inet6|grep -E 'ens|eno|vbr|enp|enx|eth|em|wl|ww'|awk '{print $2}'|cut -f1 -d '/'|head -1`
        ;;
        *)
        server_ip=`ip addr|grep inet|grep -v inet6|grep -E 'ens|eno|vbr|enp|enx|eth|em|wl|ww'|awk '{print $2}'|cut -f1 -d '/'|head -1`
         ;;
    esac
    echo ${server_ip}
}

function optf(){
	eval A='('$*')'
	for i in ${!A[*]}
	do
		OPT=${A[$i]}
		if [[ $OPT == -D* ]];then
			JAVA_OPTS=" $JAVA_OPTS $OPT"
			unset A[$i]
		fi
	done
	echo ${JAVA_OPTS}
}

function capacity(){
	NUM=$(grep -oE '[0-9]+' <<< "$1")
	UNIT=$(grep -oi '[KMGT]' <<< "$1")
	if [[ "$UNIT" == "K" || "$UNIT" == "k" ]];then
		let NUM=$NUM*1024
	fi
	if [[ "$UNIT" == "M" || "$UNIT" == "m" ]];then
		let NUM=$NUM*1024*1024
	fi
	if [[ "$UNIT" == "G" || "$UNIT" == "g" ]];then
		let NUM=$NUM*1024*1024*1024
	fi
	if [[ "$UNIT" == "T" || "$UNIT" == "t" ]];then
		let NUM=$NUM*1024*1024*1024*1024
	fi
	echo ${NUM}
}
function heapf(){
	JAVA_HEAP_XMS=""
	JAVA_HEAP_XMX=""
	eval A='('$*')'
	for i in ${!A[*]}
	do
		OPT=${A[$i]}
		if [[ $OPT == -Xms* ]];then
			JAVA_HEAP_XMS="${OPT#-Xms}"
			unset A[$i]
			continue;
		fi
		if [[ $OPT == -Xmx* ]];then
			JAVA_HEAP_XMX="${OPT#-Xmx}"
			unset A[$i]
			continue;
		fi
		if [[ $OPT == -X* ]];then
			JAVA_HEAP_OPTS=" $JAVA_HEAP_OPTS $OPT"
			unset A[$i]
		fi
	done
	
	if [[ -n "${JAVA_HEAP_XMS}" || -n "${JAVA_HEAP_XMX}" ]] ; then
		if [ -z "${JAVA_HEAP_XMS}" ] ; then
			JAVA_HEAP_XMS=${JAVA_HEAP_XMX}
		fi
		if [ -z "${JAVA_HEAP_XMX}" ] ; then
			JAVA_HEAP_XMX=${JAVA_HEAP_XMS}
		fi
		let min=`capacity ${JAVA_HEAP_XMS}`
		let max=`capacity ${JAVA_HEAP_XMX}`
		if (( min > max )) ; then
			JAVA_HEAP_XMX=${JAVA_HEAP_XMS}
		fi
		JAVA_HEAP_OPTS=" $JAVA_HEAP_OPTS -Xms$JAVA_HEAP_XMS -Xmx$JAVA_HEAP_XMX"
	fi
	echo ${JAVA_HEAP_OPTS}
}

function active(){
	eval A='('$*')'
	for i in ${!A[*]}
	do
		OPT=${A[$i]}
		if [[ $OPT == -Dspring.profiles.active* ]];then
			ENV_ACTIVE=${OPT##*=}
		fi
	done
	echo ${ENV_ACTIVE}
}

CONF=${BASE_BIN}/config/application.properties
ENV_ACTIVE=`active $*`
if [ -e $CONF -a -n "${ENV_ACTIVE}" ] ; then
	echo "ENV:${ENV_ACTIVE}"
	sed -i "s#^spring.profiles.active=.*#spring.profiles.active=$(echo ${ENV_ACTIVE})#g" $CONF
fi
if [ -e $CONF -a -z "${ENV_ACTIVE}" ] ; then
	sed -i '/^#/d' $CONF
	ENV_ACTIVE=`sed '/spring.profiles.active/!d;s/.*=//' $CONF | tr -d '\r'`
fi
if [ -e $CONF -a -n "${HSM_DATABASE_CODE}" ] ; then
	echo "DATABASE:${HSM_DATABASE_CODE}"
	if [ "$HSM_DATABASE_CODE" == "KingbaseES" ] ; then
		HSM_DATABASE_CODE=kingbase;
	fi;
	sed -i "s#^spring.profiles.include=.*#spring.profiles.include=$(echo ${HSM_DATABASE_CODE})#g" $CONF
fi
echo "ENV_ACTIVE:${ENV_ACTIVE}"

LOG_CONF=${BASE_BIN}/logback-product.xml
APP_NAME=${APP_BOOT}-${ENV_ACTIVE//,/_}
HTTP_PORT=`sed '/^server.port/!d;s/server.port=//' $CONF | tr -d '\r'`
SERVER_IP=`localIP`

ACTIVE_CONF=${BASE_BIN}/config/application-${ENV_ACTIVE}.properties
if [ -f ${ACTIVE_CONF} ] ; then
	PORT=`sed '/^server.port/!d;s/server.port=//' $ACTIVE_CONF | tr -d '\r'`;
	if [ -n "$PORT" ] ; then
		HTTP_PORT=$PORT;
	fi;
fi
echo "SERVER_IP:${SERVER_IP},HTTP_PORT:${HTTP_PORT}"

if [ -n "${APP_NAME}" ] ; then
	kid=`ps -ef|grep ${APP_BOOT} |grep -v grep|grep -v bash|awk '{print $2}'`
	echo [${SERVER_IP}]pid[$kid] from `uname -o`[`uname -p`] system process!
fi

if [ -n "$kid" ] ; then
	echo [${SERVER_IP}] ${APP_NAME} process [$kid] is Running!
fi

if [ -n "${HTTP_PORT}" -a ! -z "${HTTP_PORT}" ] ; then
	occupy=`netstat -anp|grep -v grep|grep :${HTTP_PORT}|grep 'LISTEN'|awk '{print $7}'|cut -f1 -d '/'|head -1`
	if [ -n "$occupy" ] ; then
		echo [${SERVER_IP}] Port[${HTTP_PORT}] is occupied[pid:$occupy]!
		ps -ef|grep -v grep|grep $occupy
		exit 1
	fi
fi

if [ ! -d ${BASE_PATH}/logs ] ; then
	mkdir -p ${BASE_PATH}/logs
else
  	rm -rf ${BASE_PATH}/logs/*
fi

if [ ! -d ${HSM_HOME}/logs/${APP_BOOT} ] ; then
	ln -s ${BASE_PATH}/logs ${HSM_HOME}/logs/${APP_BOOT}
fi

if [ -f ${LOG_CONF} ] ; then
	sed -i "s#^appender.rolling.fileName=.*#appender.rolling.fileName=$(echo ${BASE_PATH}/logs/system_${ENV_ACTIVE}.log)#g" ${LOG_CONF}
	sed -i "s#^appender.rolling.filePattern=.*#appender.rolling.filePattern=$(echo ${BASE_PATH}/logs/system_${ENV_ACTIVE}_%d{yyyy-MM-dd}-%i.log.gz)#g" ${LOG_CONF}
fi

if [ "$JAVA_HOME" != "" ]; then
  JAVA="$JAVA_HOME/bin/java"
else
  JAVA=java
fi

daemon=true
if [ "$1" == "-Ddaemon=false" ] ; then
	daemon=false;
	echo "--${APP_NAME} is online !"
fi

JAVA_ENV="`optf $*`"
JAVA_HEAP_OPTS="`heapf $*`"
if [ -z "$JAVA_HEAP_OPTS" ]; then
	JAVA_HEAP_OPTS=" -Xms512M -Xmx512M -Xss1m -XX:+UseContainerSupport -XX:MaxRAMPercentage=80.0 -XX:+UseG1GC"
	#JAVA_HEAP_OPTS=" -Xms128M -Xmx256M -Xss1m -XX:+UseContainerSupport -XX:MaxRAMPercentage=80.0 -XX:+UseConcMarkSweepGC"
else
	if [[ $JAVA_HEAP_OPTS != *-Xms* ]];then
		JAVA_HEAP_OPTS="$JAVA_HEAP_OPTS -Xms512M"
	fi;
	if [[ $JAVA_HEAP_OPTS != *-Xmx* ]];then
		JAVA_HEAP_OPTS="$JAVA_HEAP_OPTS -Xmx512M"
	fi;
	if [[ $JAVA_HEAP_OPTS != *-Xss* ]];then
		JAVA_HEAP_OPTS="$JAVA_HEAP_OPTS -Xss1m"
	fi;
	if [[ $JAVA_HEAP_OPTS != *-XX:+UseContainerSupport* ]];then
		JAVA_HEAP_OPTS="$JAVA_HEAP_OPTS -XX:+UseContainerSupport"
	fi;
	if [[ $JAVA_HEAP_OPTS != *-XX:MaxRAMPercentage* ]];then
		JAVA_HEAP_OPTS="$JAVA_HEAP_OPTS -XX:MaxRAMPercentage=80.0"
	fi;
	if [[ $JAVA_HEAP_OPTS != *-XX:+Use*GC* ]];then
		JAVA_HEAP_OPTS="$JAVA_HEAP_OPTS -XX:+UseG1GC"
	fi;
fi
if [ -d ${BASE_PATH}/lib ] ; then
	JAVA_HEAP_OPTS="$JAVA_HEAP_OPTS -Dloader.path=${BASE_PATH}/lib/"
fi
echo "JAVA_HEAP_OPTS:$JAVA_HEAP_OPTS"
JAVA_OPTS="-server $JAVA_ENV $JAVA_HEAP_OPTS -DAPP_NAME=${APP_BOOT} -Dbase.path=${BASE_PATH} -XX:+UseCompressedOops -XX:+UnlockExperimentalVMOptions -XX:+UseCGroupMemoryLimitForHeap"

if [ -e $CONF -a -d ${BASE_PATH}/logs ]
then
	set timeout 60
	echo -------------------------------------------------------------------------------------------
	echo ------$JAVA_OPTS
	cd ${BASE_BIN}
	for file in "${BASE_BIN}"/*.jar
	do
	    file=${file##*/}
	    filename=${file%.*}
	    if [[ $file == *-sources.jar ]];then
	    	continue;
	    fi
	    app=$file
	    echo -----------------file=${file},filename=${filename},app=$app------------------
	    if [[ $filename =~ $APP_BOOT ]]; then
	    	app=$file
	    	echo app jar:$app
	    	break;
	    fi
	done
	
	cd ${BASE_PATH}
	CLASSPATH="${BASE_PATH}/config:$CLASSPATH";
	echo ==============================================================
	echo PATH: ${BASE_PATH}
	echo APP: ${APP_BOOT}
	echo VERSION: $(echo "$app"|awk -F"${APP_BOOT}-|.jar" '{print $2}')
	echo ARCH: `uname -m`
	echo OS: `sed '/PRETTY_NAME/!d;s/.*=//' /etc/os-release`
	echo JAVA_OPTS: ${JAVA_OPTS}
	echo CLASSPATH: ${CLASSPATH}
	echo ==============================================================
	echo ${APP_NAME} Starting[daemon=$daemon] ...
	if $daemon; then
		$JAVA $JAVA_OPTS -classpath .:$CLASSPATH -jar ${BASE_BIN}/$app ${A[*]} --logging.config=$LOG_CONF >/dev/null 2>${BASE_PATH}/logs/error_${ENV_ACTIVE}.log &
	else 
		$JAVA $JAVA_OPTS -classpath .:$CLASSPATH -jar ${BASE_BIN}/$app ${A[*]} --logging.config=$LOG_CONF >/dev/null 2>${BASE_PATH}/logs/error_${ENV_ACTIVE}.log
	fi
	echo ${APP_NAME} Finish ...
	DEV_LOOPS=0;
	while(true);
	do
		sleep 5;
		if $linux; then
			kpid=`ps -ef|grep java|grep "${APP_BOOT}"|grep -v grep|awk '{print $2}'`
		else 
			kpid=`ps -ef|grep java|grep "${APP_BOOT}"|grep -v grep|awk '{print $2}'`
		fi
		
		if [ "${kpid}" != "" ] ; then
			echo "[pid:${kpid}]OK! cost:${DEV_LOOPS}"
			${kpid} > ${APP_BOOT}.pid
			break;
		fi
		
		if [ ${DEV_LOOPS} -gt 10 ] ; then
			echo "[pid:${kpid}]NO! cost:${DEV_LOOPS}"
			break;
		else
			let DEV_LOOPS=${DEV_LOOPS}+1;
			printf "...";
		fi
	done;
	
  	if [ "${kpid}" != "" ] ; then
		echo "=========>`hostname`(${SERVER_IP}):${APP_BOOT}[pid:${kpid}]STARTUP SUCCESS!"
		echo "=========>top -c -p ${kpid}"
	else
		echo "=========>`hostname`(${SERVER_IP}):${APP_BOOT}[pid:${kpid}]STARTUP FAIL!"
		exit 1
	fi
	echo -------------------------------------------------------------------------------------------
else
	echo "${APP_NAME} config([$ENV_ACTIVE]$CONF) Or logs direction is not exist,please create first!"
	exit 1
fi