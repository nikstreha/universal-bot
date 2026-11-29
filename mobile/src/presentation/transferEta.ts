import type {Transfer} from '../domain/models';

const transferring=new Set(['queued','preparing','uploading']);
const idleLimitMs=8000;

export interface TransferSample {
  at:number;
  progress:Map<string,number>;
  rate:number;
  lastProgressAt:number;
}

export function sampleTransferEta(rows:readonly Transfer[],previous:TransferSample|undefined,now:number) {
  let remaining=0;
  let active=false;
  let delta=0;
  const progress=new Map<string,number>();
  for(const row of rows) {
    const bytes=Math.max(0,Math.min(row.size,row.progress));
    const before=previous?.progress.get(row.id);
    if(before!==undefined)delta+=Math.max(0,bytes-before);
    progress.set(row.id,bytes);
    if(transferring.has(row.state)) {
      active=true;
      remaining+=Math.max(0,row.size-bytes);
    }
  }
  const elapsed=previous?now-previous.at:0;
  const lastProgressAt=delta>0?now:previous?.lastProgressAt??0;
  let rate=previous?.rate??0;
  if(!active||now-lastProgressAt>idleLimitMs)rate=0;
  else if(delta>0&&elapsed>0) {
    const measured=delta*1000/elapsed;
    rate=rate>0?rate*0.65+measured*0.35:measured;
  }
  const sample={at:now,progress,rate,lastProgressAt};
  const seconds=active&&remaining>0&&rate>0?Math.ceil(remaining/rate):null;
  return {sample,active,seconds};
}

export function formatTransferEta(seconds:number):string {
  if(seconds<60)return `${Math.ceil(seconds/5)*5} с`;
  const minutes=Math.ceil(seconds/60);
  if(minutes<60)return `${minutes} мин`;
  const hours=Math.floor(minutes/60);
  const rest=minutes%60;
  return rest>0?`${hours} ч ${rest} мин`:`${hours} ч`;
}
