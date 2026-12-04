#!/usr/bin/env python3
"""One-time root activation of the reviewed backend's persistent importer.
No API keys are printed or requested. No provider generation is sent by this script.
The application schedules subsequent work under a recorded source permission.
"""
import argparse
from datetime import datetime, timezone
import calendar
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import urllib.request
import urllib.parse

RUN='public-auto-import-20261203'
UNIT='shelterconnect-public-import-activate-20261203'
ROOT=Path('/var/lib/shelterconnect/operator-changes')/RUN
REPORT=Path('/home/minipc/shelter-public-import-status-20261203.json')
STEP='initializing'
FLAGS={'PUBLIC_ANIMAL_IMPORT_ENABLED':'true','ASSET_GENERATION_ENABLED':'true','ASSET_WORKER_ENABLED':'true',
       'ASSET_AUTO_IMPORT_ENABLED':'false','ASSET_VISUAL_WARNINGS_ONLY':'true','PUBLIC_ANIMAL_SYNC_ENABLED':'true'}


def literal(value):return "'"+str(value).replace("'","''")+"'"
def stamp():return datetime.now(timezone.utc).isoformat()
def discovery_start(today):
    month=today.year*12+today.month-1-3
    year,zero_based_month=divmod(month,12)
    return today.replace(year=year,month=zero_based_month+1,day=min(today.day,calendar.monthrange(year,zero_based_month+1)[1]))
def parse_sql_json(raw):
    # psql -At emits transaction command tags; json_agg may span physical lines.
    # Parse the entire single JSON value rather than only its first line.
    if len(raw.encode())>1048576:raise RuntimeError('Bounded operational result exceeded')
    payload='\n'.join(line for line in raw.splitlines() if line.strip() not in {'BEGIN','COMMIT','ROLLBACK'})
    result=json.loads(payload)
    if not isinstance(result,dict):raise RuntimeError('Unexpected operational result type')
    return result


def record_observation_failure(failure):
    base=json.loads((ROOT/'status.json').read_text())
    base.update(verification='observation_failed',observer_error_type=type(failure).__name__)
    return publish(base)


def merge_flags(original, flags):
    keys='|'.join(re.escape(k) for k in flags)
    text=''.join(line for line in original.decode().splitlines(keepends=True)
                 if not re.match(r'^\s*(?:export\s+)?(?:'+keys+r')\s*=',line))
    if text and not text.endswith('\n'):text+='\n'
    return (text+''.join(k+'='+json.dumps(v)+'\n' for k,v in flags.items())).encode()


def atomic(path,data,mode=0o600):
    fd,name=tempfile.mkstemp(prefix='.public-import-',dir=path.parent)
    try:
        with os.fdopen(fd,'wb') as f:f.write(data);f.flush();os.fsync(f.fileno())
        os.chmod(name,mode);os.replace(name,path)
    finally:
        if os.path.exists(name):os.unlink(name)


def publish(report):
    report=dict(report,checked=stamp(),generation_requests_sent_by_installer=0,key_printed=False)
    atomic(ROOT/'status.json',json.dumps(report,ensure_ascii=False,indent=2).encode())
    atomic(REPORT,json.dumps(report,ensure_ascii=False,indent=2).encode())
    user=pwd.getpwnam('minipc');os.chown(REPORT,user.pw_uid,user.pw_gid)
    return report


def get_json(opener,url,headers=None):
    with opener.open(urllib.request.Request(url,headers=headers or {}),timeout=30) as r:
        data=r.read(262145)
        if len(data)>262144:raise RuntimeError('Bounded verification response exceeded')
        return json.loads(data)


def perform(expected):
    sys.path.insert(0,'/opt/shelterconnect/tools/linux')
    from server_ops import CONF,load,envread,sql,health,lock,http_opener
    global STEP
    STEP='waiting_for_reviewed_deployment'
    # Wait outside the operation lock, allowing the existing deployment timer to finish.
    for _ in range(120):
        deployed=load(Path('/var/lib/shelterconnect/last-status.json'))
        if deployed.get('phase')=='deployed' and deployed.get('deployed_commit')==expected:break
        time.sleep(5)
    else:raise RuntimeError('Expected reviewed commit was not deployed')
    STEP='server_preflight'
    with lock():
        database=load(CONF/'database-credentials.json')['app_database']
        if not re.fullmatch(r'shelter_prod_[a-z0-9_]+',database):raise RuntimeError('Unexpected production database')
        def query(statement):
            return parse_sql_json(sql(statement,db=database))
        envfile=CONF/'backend.env';original=envfile.read_bytes();env=envread(envfile)
        if not all(env.get(k) for k in ['PIXELLAB_API_KEY','DATA_GO_KR_SERVICE_KEY','OPENAI_API_KEY']):raise RuntimeError('A required server credential is missing')
        if env.get('AI_ENABLED','false').lower()!='true':raise RuntimeError('Behavior AI must already be explicitly enabled')
        if env.get('STORAGE_BACKEND')!='local':raise RuntimeError('Expected the existing private local image store')
        provider='sb:'+hashlib.sha256((env['SUPABASE_URL'].rstrip('/')+'/auth/v1').encode()).hexdigest()[:32]
        probe=query("""BEGIN READ ONLY;
SELECT json_build_object(
 'v35',EXISTS(SELECT 1 FROM shelter.flyway_schema_history WHERE version='35' AND success),
 'control',(SELECT row_to_json(c) FROM shelter.public_import_control c),
 'active_jobs',(SELECT count(*) FROM shelter.asset_jobs WHERE status IN ('QUEUED','RUNNING','OUTCOME_UNKNOWN')),
 'scope',(SELECT json_build_object('user',a.id,'shelter',p.shelter_id) FROM shelter.asset_source_permissions p
  JOIN shelter.shelter_memberships m ON m.shelter_id=p.shelter_id AND m.status='ACTIVE' AND m.role IN ('STAFF','MANAGER')
  JOIN shelter.app_users a ON a.id=m.user_id AND a.auth_subject ~ '^[0-9a-fA-F-]{36}$' AND a.disabled_at IS NULL
    AND a.auth_provider="""+literal(provider)+"""
  JOIN shelter.shelters s ON s.id=p.shelter_id AND s.approval_status='APPROVED'
  WHERE p.revoked_at IS NULL AND p.pixellab_allowed AND p.derivatives_allowed
  ORDER BY (p.source_key='public-api-auto-v1') DESC,(a.role='OPERATOR') DESC,(SELECT count(*) FROM shelter.asset_jobs j WHERE j.permission_id=p.id AND j.status='APPROVED') DESC,p.id LIMIT 1),
 'care',(SELECT min(public_care_reg_no) FROM shelter.shelters WHERE is_public AND approval_status='APPROVED'),
 'public_shelters',(SELECT count(*) FROM shelter.shelters WHERE is_public AND approval_status='APPROVED' AND public_care_reg_no IS NOT NULL)
);ROLLBACK;""")
        if not probe['v35'] or not probe['scope'] or not probe['care']:raise RuntimeError('Migration, authorized management identity or public shelter is missing')
        if probe['control']['daily_limit']!=0:raise RuntimeError('Unlimited admission migration is not applied')
        if probe['control']['enabled'] and all(env.get(k)==v for k,v in FLAGS.items()):
            health()
            publish({'phase':'already_enabled','deployed_commit':expected,'daily_limit':0,'daily_limit_unlimited':True,
                     'publication_mode':'GENERATION_COMPLETE','approval_required':False,'discovery_scope':'RECENT_THREE_MONTHS_PROTECTED','lookback_months':3,
                     'serial_imports':True,'tail_wag_enabled':False,'visual_findings':'warnings','backend_health':'UP'});return
        if probe['active_jobs']:raise RuntimeError('Settle unrelated queued or unknown jobs before enabling the shared worker')
        STEP='provider_balance'
        opener=http_opener()
        balance=get_json(opener,'https://api.pixellab.ai/v2/balance',{'Authorization':'Bearer '+env['PIXELLAB_API_KEY']})
        subscription=balance.get('subscription') or {};credits=balance.get('credits') or {}
        remaining=subscription.get('generations',0)
        if not any(isinstance(n,(int,float)) and not isinstance(n,bool) and n>0 for n in [remaining,credits.get('usd',0)]):raise RuntimeError('Provider has no remaining generation balance')
        from zoneinfo import ZoneInfo
        today=datetime.now(ZoneInfo('Asia/Seoul')).date()
        params={'serviceKey':urllib.parse.unquote(env['DATA_GO_KR_SERVICE_KEY']),'upkind':'417000','state':'protect',
                'care_reg_no':probe['care'],'bgnde':discovery_start(today).strftime('%Y%m%d'),'endde':today.strftime('%Y%m%d'),
                'pageNo':'1','numOfRows':'20','_type':'json'}
        STEP='government_discovery'
        source=get_json(opener,'https://apis.data.go.kr/1543061/abandonmentPublicService_v2/abandonmentPublic_v2?'+urllib.parse.urlencode(params))
        response=source.get('response',{});body=response.get('body',{})
        if response.get('header',{}).get('resultCode')!='00' or not isinstance(body.get('totalCount'),int):raise RuntimeError('Official discovery API verification failed')
        # Keep the exact previous configuration and control for rollback/audit, root-only.
        STEP='recording_permission_and_control'
        if not (ROOT/'before.env').exists():
            atomic(ROOT/'before.env',original);atomic(ROOT/'before-control.json',json.dumps(probe['control']).encode())
        import uuid
        permission=str(uuid.uuid5(uuid.NAMESPACE_URL,'https://api.shelterconnect.win/operations/public-api-auto-v1'))
        actor,scope=probe['scope']['user'],probe['scope']['shelter']
        audit=query("""BEGIN;
INSERT INTO shelter.asset_source_permissions(id,shelter_id,source_key,source_kind,permission_note,derivatives_allowed,pixellab_allowed,auto_generate,recorded_by)
VALUES ("""+','.join([literal(permission),literal(scope),"'public-api-auto-v1'","'SHELTER'",literal('사용자의 2026-12-03 공식 API 신규 보호 강아지 자동 수집·원본 저장·PixelLab 전송·도트 생성 완료 즉시 공개 요청. 기존 승인·공개 보호소 한정, 일일 접수 수 제한 없음, 꼬리 제외, 미관 경고 보존, 재생성 금지. 원문 전재이며 직접 관찰로 표시하지 않음.'),"true","true","false",literal(actor)])+""")
ON CONFLICT(id) DO NOTHING;
DO $g$ BEGIN
 IF NOT EXISTS(SELECT 1 FROM shelter.asset_source_permissions WHERE id="""+literal(permission)+""" AND shelter_id="""+literal(scope)+""" AND source_key='public-api-auto-v1' AND revoked_at IS NULL AND derivatives_allowed AND pixellab_allowed AND NOT auto_generate)
 THEN RAISE EXCEPTION 'Existing permission differs'; END IF;
END $g$;
UPDATE shelter.public_import_control SET enabled=true,permission_id="""+literal(permission)+""",daily_limit=0,next_scan_at=now(),last_error=NULL,lease_token=NULL,lease_until=NULL;
SELECT json_build_object('permission_id',"""+literal(permission)+""",'public_shelters',"""+str(probe['public_shelters'])+""");COMMIT;""")
        atomic(ROOT/'activation.json',json.dumps(audit).encode())
        try:
            STEP='restarting_and_verifying_backend'
            info=envfile.stat();atomic(envfile,merge_flags(original,FLAGS),stat.S_IMODE(info.st_mode));os.chown(envfile,info.st_uid,info.st_gid)
            subprocess.run(['systemctl','restart','shelterconnect-backend.service'],check=True,capture_output=True,timeout=90);health()
        except Exception:
            atomic(envfile,original,stat.S_IMODE(info.st_mode));os.chown(envfile,info.st_uid,info.st_gid)
            sql("UPDATE shelter.public_import_control SET enabled=false,last_error='ACTIVATION_ROLLED_BACK';",db=database)
            subprocess.run(['systemctl','restart','shelterconnect-backend.service'],check=True,capture_output=True,timeout=90);health();raise
        publish({'phase':'enabled','deployed_commit':expected,'daily_limit':0,'daily_limit_unlimited':True,'discovery_scope':'RECENT_THREE_MONTHS_PROTECTED','lookback_months':3,'public_shelters':probe['public_shelters'],
                 'serial_imports':True,'tail_wag_enabled':False,'publication_mode':'GENERATION_COMPLETE','approval_required':False,'visual_findings':'warnings','remaining_generations':remaining,
                 'backend_health':'UP','operator_audit':str(ROOT)})


def observe_first_result():
    """Bounded, read-only receipt for the caller; importer operation does not depend on this monitor."""
    sys.path.insert(0,'/opt/shelterconnect/tools/linux')
    from server_ops import CONF,load,sql
    database=load(CONF/'database-credentials.json')['app_database']
    if not re.fullmatch(r'shelter_prod_[a-z0-9_]+',database):raise RuntimeError('Unexpected monitoring database')
    base=json.loads((ROOT/'status.json').read_text())
    if base.get('phase') not in ['enabled','already_enabled']:return
    for _ in range(180):
        progress=parse_sql_json(sql("""BEGIN READ ONLY;
SELECT json_build_object(
 'enabled',(SELECT enabled FROM shelter.public_import_control WHERE singleton),
 'last_error',(SELECT last_error FROM shelter.public_import_control WHERE singleton),
 'last_scan_at',(SELECT last_scan_at FROM shelter.public_import_control WHERE singleton),
 'daily_limit',(SELECT daily_limit FROM shelter.public_import_control WHERE singleton),
 'stages',(SELECT coalesce(json_object_agg(stage,n),'{}'::json) FROM
   (SELECT stage,count(*) n FROM shelter.public_import_items GROUP BY stage) q),
 'recent',(SELECT coalesce(json_agg(q),'[]'::json) FROM
   (SELECT i.animal_id,i.stage,i.dog_id,i.job_id,i.failure_code,i.updated_at,j.status asset_status,
      (SELECT count(*) FROM shelter.styled_asset_steps s WHERE s.job_id=i.job_id AND s.status='SUCCEEDED') completed_steps,
      (SELECT count(*) FROM shelter.styled_asset_steps s WHERE s.job_id=i.job_id) total_steps
    FROM shelter.public_import_items i LEFT JOIN shelter.asset_jobs j ON j.id=i.job_id
    ORDER BY i.updated_at DESC LIMIT 10) q)
);ROLLBACK;""",db=database))
        progress['observed_at']=stamp();base['progress']=progress;base['verification']='observing_imports'
        base['first_dog_published']=progress['stages'].get('PUBLISHED',0)>0
        if not progress['enabled']:base['verification']='needs_attention'
        publish(base)
        if base['verification']=='needs_attention':return
        time.sleep(15)
    base['verification']='observation_complete';publish(base)


def launch(expected):
    if ROOT.exists() and (ROOT/'status.json').exists():
        previous=json.loads((ROOT/'status.json').read_text())
        active=subprocess.run(['systemctl','show',UNIT,'--property=ActiveState','--value'],capture_output=True,timeout=10)
        if active.stdout.decode().strip() in ['active','activating']:
            print(json.dumps(previous,ensure_ascii=False,indent=2));return
    ROOT.mkdir(parents=True,mode=0o700,exist_ok=True)
    atomic(ROOT/'activate.py',Path(__file__).read_bytes())
    publish({'phase':'starting','expected_commit':expected})
    subprocess.run(['systemd-run','--no-block','--unit='+UNIT,'--collect','--property=Type=oneshot','--property=RuntimeMaxSec=65min',
                    '/usr/bin/python3','-I',str(ROOT/'activate.py'),'--expected-commit',expected,'--worker'],check=True,capture_output=True,timeout=15)
    print(json.dumps({'phase':'started','status_file':str(REPORT),'unit':UNIT},indent=2))


if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('--expected-commit',required=True);parser.add_argument('--worker',action='store_true');args=parser.parse_args()
    if os.geteuid()!=0:raise SystemExit('Run with sudo; secrets stay in the root-only configuration.')
    if not re.fullmatch(r'[0-9a-f]{40}',args.expected_commit):raise SystemExit('Exact reviewed commit required')
    if args.worker:
        try:
            perform(args.expected_commit)
        except Exception as failure:
            publish({'phase':'needs_attention','step':STEP,'error_type':type(failure).__name__,'http_status':getattr(failure,'code',None) if isinstance(getattr(failure,'code',None),int) else None})
        else:
            try:observe_first_result()
            except Exception as failure:record_observation_failure(failure)
    else:launch(args.expected_commit)
