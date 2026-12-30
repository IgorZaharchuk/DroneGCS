# Auto-generated one-click training entry point for DroneGCS YOLO26n Hybrid W8A8 1088.
LAUNCHER_BUILD_ID='2026-12-30-a10-v20-epoch-progress'
print('DRONEGCS_LAUNCHER_BUILD',LAUNCHER_BUILD_ID)
# Keep in sync with the canonical A10 notebook; prepared stages stay on the A10 volume.


from pathlib import Path
from collections import Counter
from datetime import datetime, timezone
import os, json, random, shutil, zipfile, math, hashlib, time, pickle, csv, subprocess
import requests, yaml
from PIL import Image
from tqdm.auto import tqdm
import numpy as np
ROOT=Path('/home/ubuntu/dronegcs-work')
RUN=ROOT/'run'
PROGRESS_PATH=RUN/'training-progress.json'
DRIVE_ROOT=ROOT/'drive'/'DroneGCS'/'YOLO26n_Hybrid_W8A8_1088'
DRIVE_ARCHIVES=DRIVE_ROOT/'archives'
DRIVE_OUT=DRIVE_ROOT
INDEX_ARCHIVE_DIR=DRIVE_ROOT/'training_cache'
CHECKPOINT_ARCHIVES=DRIVE_ROOT/'training_checkpoints'
for p in (DRIVE_ARCHIVES,DRIVE_OUT,INDEX_ARCHIVE_DIR,CHECKPOINT_ARCHIVES): p.mkdir(parents=True,exist_ok=True)

# Import the already downloaded recovery archive into the canonical local path.
# This copies bytes only; it does not deserialize, modify, or restart the checkpoint.
for recovery_name in ('recovery_latest.zip','recovery_previous.zip'):
    inspected=ROOT/'recovery_inspection'/recovery_name
    canonical=CHECKPOINT_ARCHIVES/recovery_name
    if not canonical.is_file() and inspected.is_file():
        shutil.copy2(inspected,canonical)
        print('RECOVERY_ARCHIVE_IMPORTED',inspected,'->',canonical)

# Prepared datasets live on the A10 persistent volume. Only recovery artifacts
# are copied to the Swedish VDS; no cloud-drive OAuth is required.
VDS_BACKUP_HOST='185.153.181.90'
VDS_BACKUP_USER='zip'
VDS_BACKUP_PREFIX='YOLO26n_Hybrid_W8A8_1088'
VDS_BACKUP_KEY=Path.home()/'.ssh'/'dronegcs_backup'

def _vds_remote_name(path):
    rel=Path(path).relative_to(DRIVE_ROOT).as_posix()
    return VDS_BACKUP_PREFIX+'__'+rel.replace('/','__')

def sync_to_vds(path):
    path=Path(path)
    if not path.is_file():
        return
    if shutil.which('rsync') is None:
        raise RuntimeError('rsync is required for the Swedish VDS recovery backup.')
    if not VDS_BACKUP_KEY.is_file():
        raise RuntimeError(f'VDS backup SSH key missing: {VDS_BACKUP_KEY}')
    remote=f'{VDS_BACKUP_USER}@{VDS_BACKUP_HOST}:/{_vds_remote_name(path)}'
    ssh_cmd=f'ssh -i {VDS_BACKUP_KEY} -o IdentitiesOnly=yes -o BatchMode=yes -o StrictHostKeyChecking=yes'
    cmd=['rsync','-a','--checksum','--timeout=300','-e',ssh_cmd,str(path),remote]
    subprocess.run(cmd,check=True)

DRONEGCS_MODE_EARLY=os.environ.get('DRONEGCS_MODE','preflight').strip().lower()

def verify_vds_backup_channel():
    if DRONEGCS_MODE_EARLY in ('resume_batch_check','resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check'):
        print('VDS_BACKUP_PREFLIGHT_SKIPPED_READ_ONLY_DIAGNOSTIC',DRONEGCS_MODE_EARLY)
        return
    if shutil.which('rsync') is None:
        raise RuntimeError('rsync is required for the Swedish VDS recovery backup.')
    if not VDS_BACKUP_KEY.is_file():
        raise RuntimeError(f'VDS backup SSH key missing: {VDS_BACKUP_KEY}')
    probe=DRIVE_ROOT/'.vds_backup_probe.txt'
    probe.write_text('DroneGCS A10 to Swedish VDS backup channel\\n')
    try:
        sync_to_vds(probe)
    finally:
        probe.unlink(missing_ok=True)
    print('VDS_BACKUP_CHANNEL_PREFLIGHT_OK',VDS_BACKUP_USER+'@'+VDS_BACKUP_HOST)

verify_vds_backup_channel()

SEED=26026
random.seed(SEED); np.random.seed(SEED)
WORK=ROOT/'yolo26n_hybrid_1088'
DL=DRIVE_ARCHIVES; RAW=WORK/'raw'; OUT=WORK/'prepared'; CAL=WORK/'calibration'
for p in (DL,RAW,OUT,CAL): p.mkdir(parents=True,exist_ok=True)
IMGSZ=1088; CROP=1080; PAD=4
MODEL_INIT='yolo26n.pt'  # COCO initialization only; no COCO images mixed
# A10 profile selected from the measured throughput benchmark: batch 6 / workers 6.
# Resume the existing optimizer state toward an 80-epoch horizon; adaptive plateau stopping owns termination.
EPOCHS=80; BATCH=6; WORKERS=6
DEVICE_MODE='A10'  # Immers.cloud Tesla A10 only; CPU may only validate recovery artifacts, never train.
CPU_BATCH=2  # Gradient accumulation is used by Ultralytics to preserve nominal effective batch.
CPU_WORKERS=0
CACHE_MODE=False  # Keep images on local disk; do not cache the full 100k+ set in RAM/disk
CLASSES=['person','car','bus','truck','two_three_wheeler']
NAME2ID={n:i for i,n in enumerate(CLASSES)}
SOURCES=('visdrone','bdd')
SOURCE_RATIO={'visdrone':0.50,'bdd':0.50}
print('A10 free disk GB:',round(shutil.disk_usage(ROOT).free/1024**3,1))
print('A10 persistent data root:',DRIVE_ROOT)


# Strict preflight: this fast-start path uses the prepared local stages only.
required_stages = {
    'prepared_visdrone_train_stage_v1.zip': ('visdrone','train',None),
    'prepared_visdrone_val_stage_v1.zip': ('visdrone','val',None),
    'prepared_bdd_train_stage_v2.zip': ('bdd','train','postcrop_greedy_v2'),
    'prepared_bdd_val_stage_v1.zip': ('bdd','val',None),
}
for filename, (source, split, selection_version) in required_stages.items():
    archive = DRIVE_ROOT/'training_cache'/filename
    if not archive.is_file():
        raise FileNotFoundError(f'Required prepared stage missing on the A10 persistent volume: {archive}')
    with zipfile.ZipFile(archive,'r') as z:
        bad = z.testzip()
        if bad:
            raise RuntimeError(f'Prepared stage CRC failure: {filename}: {bad}')
        meta = json.loads(z.read('stage_manifest.json'))
        expected = (meta.get('source') == source and meta.get('split') == split and
                    meta.get('imgsz') == 1088 and meta.get('crop') == 1080 and
                    meta.get('pad') == 4 and
                    meta.get('classes') == ['person','car','bus','truck','two_three_wheeler'] and
                    meta.get('image_count',0) > 0 and
                    meta.get('image_count') == meta.get('label_count'))
        if selection_version:
            expected = expected and meta.get('selection_version') == selection_version
        if not expected:
            raise RuntimeError(f'Prepared stage manifest mismatch: {filename}')
    print('A10_STAGE_PREFLIGHT_OK', filename, round(archive.stat().st_size/1024**3,2),'GiB')
index_archive=DRIVE_ROOT/'training_cache'/'training_indexes_v2.zip'
if not index_archive.is_file():
    raise FileNotFoundError(f'Required training index archive missing: {index_archive}')
with zipfile.ZipFile(index_archive,'r') as z:
    bad=z.testzip()
    if bad: raise RuntimeError(f'Training index CRC failure: {bad}')
print('A10_INDEX_PREFLIGHT_OK',index_archive.name)
free_gb = shutil.disk_usage(ROOT).free/1024**3
print('A10_FREE_DISK_GB',round(free_gb,1))
if free_gb < 18:
    raise RuntimeError(f'At least 18 GB free local disk is required to restore the prepared dataset; available {free_gb:.1f} GB')


VIS_URLS = {
 'vis_train':'https://ultralytics.com/assets/VisDrone2019-DET-train.zip',
 'vis_val':'https://ultralytics.com/assets/VisDrone2019-DET-val.zip',
}
BDD_URLS = {
 'images':'https://huggingface.co/sft2005/data_img/resolve/main/bdd100k_images_100k.zip',
 'labels':'http://128.32.162.150/bdd100k/bdd100k_labels.zip',
}

def free_gb(): return shutil.disk_usage(ROOT).free/1024**3

def prepared_stage_valid(source, split):
    stage_name='prepared_bdd_train_stage_v2.zip' if source=='bdd' and split=='train' else f'prepared_{source}_{split}_stage_v1.zip'
    archive=DRIVE_ROOT/'training_cache'/stage_name
    if not archive.is_file(): return False
    try:
        with zipfile.ZipFile(archive,'r') as z:
            if z.testzip(): return False
            meta=json.loads(z.read('stage_manifest.json'))
            if (meta.get('schema_version')!=1 or meta.get('source')!=source or meta.get('split')!=split or
                meta.get('imgsz')!=1088 or meta.get('crop')!=1080 or meta.get('pad')!=4 or
                meta.get('classes')!=['person','car','bus','truck','two_three_wheeler'] or (source=='bdd' and split=='train' and meta.get('selection_version')!='postcrop_greedy_v2')): return False
            files=meta.get('files') or []; names=set(z.namelist())
            return bool(files) and all(x.get('path') in names for x in files) and meta.get('image_count',0)>0 and meta.get('image_count')==meta.get('label_count')
    except Exception as exc:
        print('Prepared-stage preflight failed:',source,split,repr(exc)); return False

vis_stages_ready=all(prepared_stage_valid('visdrone',s) for s in ('train','val'))
bdd_stages_ready=all(prepared_stage_valid('bdd',s) for s in ('train','val'))
print('Reusable prepared stages:',{'visdrone':vis_stages_ready,'bdd':bdd_stages_ready})
def download(url, dst, min_free_gb=3):
    dst=Path(dst); dst.parent.mkdir(parents=True,exist_ok=True)
    if dst.exists() and dst.stat().st_size>1_000_000: print('Reuse',dst.name); return dst
    if free_gb()<min_free_gb: raise RuntimeError(f'Insufficient A10 disk: {free_gb():.1f} GB free')
    tmp=dst.with_suffix(dst.suffix+'.part')
    with requests.get(url,stream=True,timeout=(30,180),allow_redirects=True) as r:
        r.raise_for_status(); total=int(r.headers.get('content-length',0))
        with open(tmp,'wb') as f, tqdm(total=total or None,unit='B',unit_scale=True,desc=dst.name) as bar:
            for chunk in r.iter_content(8*1024*1024):
                if chunk: f.write(chunk); bar.update(len(chunk))
    tmp.replace(dst); return dst

def extract_and_remove(archive, dest, min_free_after=5):
    archive=Path(archive); dest=Path(dest); dest.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(archive) as z:
        items=[x for x in z.infolist() if not x.is_dir()]
        expanded=sum(x.file_size for x in items)/(1024**3)
        if free_gb()-expanded<min_free_after: raise RuntimeError(f'ZIP expands to {expanded:.1f} GB; insufficient disk headroom')
        for x in tqdm(items,desc='Extract '+archive.name,unit='file'):
            target=(dest/x.filename).resolve()
            if dest.resolve() not in target.parents: raise RuntimeError('Unsafe ZIP path: '+x.filename)
            z.extract(x,dest)
    print('Extracted; persistent local archive retained:',archive.name,'free A10 disk GB:',round(free_gb(),1))

# Source ZIPs are retained only until both transformed train/val stages are CRC- and manifest-verified.
# On reconnect, verified prepared stages are restored directly; source ZIPs are downloaded only if a stage is missing/invalid.
if vis_stages_ready:
    print('VisDrone source archives/extraction not required: both prepared stages are verified')
else:
    vis_train_ok=any(p.is_dir() for p in (RAW/'visdrone').rglob('VisDrone2019-DET-train/images'))
    vis_val_ok=any(p.is_dir() for p in (RAW/'visdrone').rglob('VisDrone2019-DET-val/images'))
    if vis_train_ok and vis_val_ok: print('Reuse extracted VisDrone train/val data')
    else:
        for key,url in VIS_URLS.items(): extract_and_remove(download(url,DL/(key+'.zip')),RAW/'visdrone')

bdd_root=RAW/'bdd'
if bdd_stages_ready:
    print('BDD source archives/extraction not required: both prepared stages are verified')
else:
    bdd_jpg_count=sum(1 for p in bdd_root.rglob('*.jpg'))
    bdd_json_count=sum(1 for p in bdd_root.rglob('*.json'))
    if bdd_jpg_count>=90000 and bdd_json_count>=1: print('Reuse extracted BDD100K:',bdd_jpg_count,'JPGs and',bdd_json_count,'JSON files')
    else:
        for key,url in BDD_URLS.items(): extract_and_remove(download(url,DL/('bdd_'+key+'.zip')),bdd_root)
        bdd_jpg_count=sum(1 for p in bdd_root.rglob('*.jpg'))
        bdd_json_count=sum(1 for p in bdd_root.rglob('*.json'))
        if bdd_jpg_count<90000 or bdd_json_count<1: raise RuntimeError(f'BDD extraction incomplete: {bdd_jpg_count} JPGs, {bdd_json_count} JSON files')
print('VisDrone + BDD100K ready. OUC disabled. Free disk GB:',round(free_gb(),1))

def transform_image_boxes(image_path, boxes):
    im=Image.open(image_path).convert('RGB'); w,h=im.size
    scale=CROP/min(w,h); nw,nh=round(w*scale),round(h*scale)
    im=im.resize((nw,nh),Image.Resampling.BILINEAR)
    x0=max(0,(nw-CROP)//2); y0=max(0,(nh-CROP)//2)
    im=im.crop((x0,y0,x0+CROP,y0+CROP))
    canvas=Image.new('RGB',(IMGSZ,IMGSZ)); canvas.paste(im,(PAD,PAD))
    result=[]
    for cid,x1,y1,x2,y2 in boxes:
        x1=x1*scale-x0+PAD; x2=x2*scale-x0+PAD
        y1=y1*scale-y0+PAD; y2=y2*scale-y0+PAD
        x1=max(PAD,min(PAD+CROP,x1)); x2=max(PAD,min(PAD+CROP,x2))
        y1=max(PAD,min(PAD+CROP,y1)); y2=max(PAD,min(PAD+CROP,y2))
        if x2-x1<2 or y2-y1<2: continue
        cx=(x1+x2)/2/IMGSZ; cy=(y1+y2)/2/IMGSZ
        bw=(x2-x1)/IMGSZ; bh=(y2-y1)/IMGSZ
        result.append(f'{cid} {cx:.6f} {cy:.6f} {bw:.6f} {bh:.6f}')
    return canvas,result

def save_pair(src, split, source, boxes):
    stem=Path(src).stem
    dst_i=OUT/source/'images'/split/(stem+'.jpg'); dst_l=OUT/source/'labels'/split/(stem+'.txt')
    dst_i.parent.mkdir(parents=True,exist_ok=True); dst_l.parent.mkdir(parents=True,exist_ok=True)
    im,lines=transform_image_boxes(src,boxes); im.save(dst_i,quality=94)
    dst_l.write_text('\n'.join(lines)+('\n' if lines else ''))
    return len(lines)

def locate(root, names):
    for name in names:
        hits=list(Path(root).rglob(name))
        if hits: return hits[0]
    return None


# Durable per-source/per-split preprocessing stages.
# Archives contain the transformed JPEGs and YOLO labels, so a reconnect can
# restore prepared data and skip the expensive image conversion.
def make_stage_signature(stage_key, source_files, extra=None):
    h=hashlib.sha256()
    h.update(json.dumps({'stage':stage_key,'imgsz':IMGSZ,'crop':CROP,'pad':PAD,
                         'classes':CLASSES,'extra':extra or []},sort_keys=True).encode())
    for p in sorted((Path(x) for x in source_files),key=lambda q:str(q)):
        st=p.stat()
        h.update(f'{p.name}|{st.st_size}|{st.st_mtime_ns}\n'.encode())
    return h.hexdigest()

def stage_archive_path(source, split):
    name='prepared_bdd_train_stage_v2.zip' if source=='bdd' and split=='train' else f'prepared_{source}_{split}_stage_v1.zip'
    return INDEX_ARCHIVE_DIR/name

def verified_stage_archive(source, split):
    archive=stage_archive_path(source,split)
    if not archive.is_file(): return False
    try:
        with zipfile.ZipFile(archive,'r') as z:
            if z.testzip(): return False
            meta=json.loads(z.read('stage_manifest.json'))
            members=set(z.namelist())
            return (meta.get('schema_version')==1 and meta.get('source')==source and meta.get('split')==split and
                meta.get('imgsz')==IMGSZ and meta.get('crop')==CROP and meta.get('pad')==PAD and meta.get('classes')==CLASSES and (source!='bdd' or split!='train' or meta.get('selection_version')==BDD_SELECTION_VERSION) and
                meta.get('image_count',0)>0 and meta.get('image_count')==meta.get('label_count') and
                bool(meta.get('files')) and all(x.get('path') in members for x in meta.get('files',[])))
    except Exception as exc:
        print('Stage verification failed:',source,split,repr(exc)); return False

def cleanup_source_after_stages(source):
    if not all(verified_stage_archive(source,s) for s in ('train','val')):
        print('KEEP_SOURCE: both prepared stages are not verified for',source); return False
    names={'visdrone':['vis_train.zip','vis_val.zip'],'bdd':['bdd_images.zip','bdd_labels.zip']}[source]
    removed=[]
    for name in names:
        p=DRIVE_ARCHIVES/name
        if p.is_file():
            removed.append((name,round(p.stat().st_size/1024**3,2))); p.unlink()
    raw_dir=RAW/source
    if raw_dir.exists(): shutil.rmtree(raw_dir); print('Removed extracted temporary source data:',raw_dir)
    print('SOURCE_ARCHIVES_CLEANED',source,removed,'Local source cleanup completed after prepared stages were verified.')
    return True

def save_prepared_stage(source, split, signature):
    folders=[OUT/source/'images'/split,OUT/source/'labels'/split]
    files=[]
    for folder in folders:
        if not folder.exists(): raise RuntimeError('Prepared stage folder missing: '+str(folder))
        files.extend(p for p in folder.iterdir() if p.is_file())
    images=[p for p in files if p.parent.parent.name=='images']
    labels=[p for p in files if p.parent.parent.name=='labels']
    if not images or {p.stem for p in images}!={p.stem for p in labels}:
        raise RuntimeError(f'Incomplete {source}/{split} prepared pairs: {len(images)} images, {len(labels)} labels or mismatched stems')
    files=sorted(files,key=lambda p:p.relative_to(OUT).as_posix())
    entries=[{'path':p.relative_to(OUT).as_posix(),'bytes':p.stat().st_size} for p in files]
    meta={'schema_version':1,'source':source,'split':split,'signature':signature,
          'created_utc':datetime.now(timezone.utc).isoformat(),'files':entries,
          'image_count':len(images),'label_count':len(labels),
          'imgsz':IMGSZ,'crop':CROP,'pad':PAD,'classes':CLASSES,
          'selection_version':BDD_SELECTION_VERSION if source=='bdd' and split=='train' else None}
    archive=stage_archive_path(source,split)
    tmp=archive.with_suffix('.zip.uploading')
    with zipfile.ZipFile(tmp,'w',compression=zipfile.ZIP_STORED) as z:
        for p in tqdm(files,desc=f'Archive {source} {split}',unit='file'):
            z.write(p,p.relative_to(OUT).as_posix())
        z.writestr('stage_manifest.json',json.dumps(meta,indent=2))
    with zipfile.ZipFile(tmp,'r') as z:
        bad=z.testzip()
        if bad:
            tmp.unlink(missing_ok=True)
            raise RuntimeError('Prepared stage archive failed CRC validation: '+str(bad))
        check=json.loads(z.read('stage_manifest.json'))
        if (check.get('signature')!=signature or len(check.get('files',[]))!=len(files) or check.get('source')!=source or check.get('split')!=split or check.get('image_count')!=len(images) or check.get('label_count')!=len(labels)):
            tmp.unlink(missing_ok=True)
            raise RuntimeError('Prepared stage archive manifest verification failed')
    os.replace(tmp,archive)
    if source=='bdd' and split=='train':
        legacy=INDEX_ARCHIVE_DIR/'prepared_bdd_train_stage_v1.zip'
        if legacy.is_file(): legacy.unlink(); print('Removed superseded BDD train stage v1 after v2 validation')
    print('PREPARED_STAGE_SAVED',source,split,'images',len(images),
          'archive_GB',round(archive.stat().st_size/1024**3,2),archive)
    cleanup_source_after_stages(source)

def restore_prepared_stage(source, split, signature=None):
    archive=stage_archive_path(source,split)
    if not archive.is_file():
        print('No prepared stage archive yet:',source,split)
        return False
    try:
        with zipfile.ZipFile(archive,'r') as z:
            bad=z.testzip()
            if bad: raise RuntimeError('CRC error: '+str(bad))
            meta=json.loads(z.read('stage_manifest.json'))
            if (meta.get('schema_version')!=1 or meta.get('source')!=source or meta.get('split')!=split or meta.get('imgsz')!=IMGSZ or meta.get('crop')!=CROP or meta.get('pad')!=PAD or meta.get('classes')!=CLASSES or (source=='bdd' and split=='train' and meta.get('selection_version')!=BDD_SELECTION_VERSION) or meta.get('image_count',0)<=0 or meta.get('image_count')!=meta.get('label_count')):
                print('Prepared stage configuration/manifest mismatch:',source,split); return False
            if signature is not None and meta.get('signature')!=signature:
                print('Prepared stage signature changed; rebuild required:',source,split); return False
            members=set(z.namelist())
            expected={x['path'] for x in meta['files']}
            if not expected or not expected.issubset(members):
                raise RuntimeError('Prepared stage archive is missing files')
            def canonical_stage_path(raw_path):
                rel=Path(raw_path)
                if rel.is_absolute() or '..' in rel.parts:
                    raise RuntimeError('Unsafe prepared-stage path: '+str(rel))
                # BDD train v2 was packaged relative to its bdd/ working
                # directory, while BDD val v1 already includes the bdd/ prefix.
                # Normalize both archive layouts into OUT/bdd/{images,labels}/<split>.
                if source=='bdd' and len(rel.parts)>=2 and rel.parts[0] in ('images','labels'):
                    rel=Path('bdd')/rel
                return rel

            for item in meta['files']:
                rel=canonical_stage_path(item['path'])
                target=(OUT/rel).resolve()
                if OUT.resolve() not in target.parents:
                    raise RuntimeError('Prepared-stage path escapes output directory')
            for item in tqdm(meta['files'],desc=f'Restore {source} {split}',unit='file'):
                archive_rel=item['path']
                rel=canonical_stage_path(archive_rel)
                target=OUT/rel
                if not target.is_file() or target.stat().st_size!=item['bytes']:
                    target.parent.mkdir(parents=True,exist_ok=True)
                    with z.open(archive_rel) as src, open(target,'wb') as dst: shutil.copyfileobj(src,dst,8*1024*1024)
                if target.stat().st_size!=item['bytes']:
                    raise RuntimeError('Restored file size mismatch: '+str(target))
        print('PREPARED_STAGE_RESTORED',source,split,'images',meta['image_count'],archive)
        return True
    except Exception as exc:
        print('Prepared stage archive is invalid; rebuilding from source:',repr(exc))
        return False


VIS_NAMES=['pedestrian','people','bicycle','car','van','truck','tricycle','awning-tricycle','bus','motor']
VIS_MAP={'pedestrian':0,'people':0,'car':1,'van':1,'bus':2,'truck':3,'bicycle':4,'motor':4,'tricycle':4,'awning-tricycle':4}
def find_vis(split):
    root=RAW/'visdrone'; dirs=list(root.rglob(f'VisDrone2019-DET-{split}'))
    if not dirs: dirs=[p for p in root.rglob('annotations') if p.is_dir() and p.parent.name.endswith(split)]
    if not dirs: raise FileNotFoundError(f'VisDrone {split} folder not found')
    d=dirs[0]; return d/'images',d/'annotations'
def convert_vis(split):
    # A verified local stage is the recovery source; do not touch RAW or reconvert it.
    if restore_prepared_stage('visdrone',split,None):
        if not verified_stage_archive('visdrone',split):
            raise RuntimeError('Restored VisDrone stage did not pass verification: '+split)
        return
    imdir,ann=find_vis(split)
    if not imdir.is_dir() or not ann.is_dir():
        raise FileNotFoundError(f'VisDrone {split} requires both image and annotation folders: {imdir} | {ann}')
    imgs=sorted(p for p in imdir.iterdir() if p.is_file() and p.suffix.lower() in ('.jpg','.jpeg','.png'))
    if not imgs:
        raise RuntimeError(f'VisDrone {split} image folder is empty: {imdir}; refusing to create an empty prepared stage')
    anns=sorted(ann.glob('*.txt'))
    if not anns:
        raise RuntimeError(f'VisDrone {split} annotation folder is empty: {ann}')
    signature=make_stage_signature('visdrone_'+split,imgs+anns)
    count=0; boxes_n=0
    for img in tqdm(imgs,desc='VisDrone '+split,unit='image'):
        ap=ann/(img.stem+'.txt')
        if not ap.is_file():
            raise FileNotFoundError('Missing VisDrone annotation: '+str(ap))
        boxes=[]
        for row in ap.read_text().splitlines():
            q=row.split(',')
            if len(q)<8 or int(float(q[4]))==0: continue
            cat=int(float(q[5]))-1
            if cat<0 or cat>=len(VIS_NAMES): continue
            name=VIS_NAMES[cat]
            if name not in VIS_MAP: continue
            x,y,w,h=map(float,q[:4]); boxes.append((VIS_MAP[name],x,y,x+w,y+h))
        boxes_n+=save_pair(img,split,'visdrone',boxes); count+=1
    out_images=list((OUT/'visdrone'/'images'/split).glob('*.jpg'))
    out_labels=list((OUT/'visdrone'/'labels'/split).glob('*.txt'))
    if count!=len(imgs) or len(out_images)!=len(imgs) or len(out_labels)!=len(imgs):
        raise RuntimeError(f'VisDrone {split} conversion incomplete: source={len(imgs)}, converted={count}, output_images={len(out_images)}, output_labels={len(out_labels)}')
    print('VisDrone',split,'images',count,'boxes',boxes_n)
    save_prepared_stage('visdrone',split,signature)
    if not verified_stage_archive('visdrone',split):
        raise RuntimeError('VisDrone prepared stage failed post-save verification: '+split)

convert_vis('train')
convert_vis('val')
print('VISDRONE_STAGES_VERIFIED', {s:verified_stage_archive('visdrone',s) for s in ('train','val')})
if not all(verified_stage_archive('visdrone',s) for s in ('train','val')):
    raise RuntimeError('VisDrone train/val stages are not both verified; source cleanup must remain blocked')


BDD_MAP={'person':0,'rider':0,'car':1,'bus':2,'truck':3,'motor':4,'bike':4}

BDD_SELECTION_VERSION='postcrop_greedy_v2'

def find_bdd_images(split):

    candidates=list((RAW/'bdd').rglob(split))

    for d in candidates:

        if d.is_dir() and any(p.suffix.lower()=='.jpg' for p in d.iterdir()): return d

    raise FileNotFoundError('BDD image directory not found for '+split)

def load_bdd_records(split):

    root=RAW/'bdd'; files=sorted(root.rglob('*.json'))

    cache_dir=DRIVE_ROOT/'training_cache'; cache_dir.mkdir(parents=True,exist_ok=True)

    cache_path=cache_dir/f'bdd_records_{split}.pkl'

    signature=[(str(p.relative_to(root)),p.stat().st_size,p.stat().st_mtime_ns) for p in files]

    if cache_path.exists():

        try:

            with open(cache_path,'rb') as f: cached=pickle.load(f)

            if cached.get('signature')==signature:

                print('BDD annotation index restored from local cache: ',split,len(cached['records']))

                return cached['records']

        except Exception as exc: print('Ignoring invalid BDD index cache:',repr(exc))

    records={}

    if not files: raise FileNotFoundError('BDD JSON labels not found')

    for p in tqdm(files,desc='Index BDD labels'):

        try: data=json.loads(p.read_text())

        except Exception: continue

        if isinstance(data,list):

            for row in data:

                if isinstance(row,dict) and row.get('name'): records[Path(row['name']).name]=row

        elif isinstance(data,dict) and data.get('name'):

            records[Path(data['name']).name]=data

        else:

            records[p.stem+'.jpg']=data

    tmp=cache_path.with_suffix('.pkl.uploading')

    with open(tmp,'wb') as f: pickle.dump({'signature':signature,'records':records},f,pickle.HIGHEST_PROTOCOL)

    os.replace(tmp,cache_path)

    print('BDD annotation index saved to local cache: ',split,len(records))

    return records

def bdd_objects(record):

    if not isinstance(record,dict): return []

    out=list(record.get('labels') or [])

    for frame in record.get('frames') or []: out.extend(frame.get('objects') or frame.get('labels') or [])

    if not out: out.extend(record.get('objects') or [])

    return out



def bdd_postcrop_features(img, record):

    """Features are measured after the exact transform_image_boxes crop/resize geometry."""

    features=set(); counts=Counter(); boxes=[]

    with Image.open(img) as im:

        width,height=im.size

        scale=CROP/min(width,height)

        nw,nh=round(width*scale),round(height*scale)

        x0=max(0,(nw-CROP)//2); y0=max(0,(nh-CROP)//2)

        thumb=im.convert('RGB').resize((nw,nh),Image.Resampling.BILINEAR).crop((x0,y0,x0+CROP,y0+CROP)).resize((32,32),Image.Resampling.BILINEAR)

        arr=np.asarray(thumb,dtype=np.uint8)

    for obj in bdd_objects(record):

        cat=obj.get('category') or obj.get('name'); box=obj.get('box2d')

        if cat not in BDD_MAP or not box: continue

        try: x1,y1,x2,y2=[float(box[k]) for k in ('x1','y1','x2','y2')]

        except Exception: continue

        if x2<=x1 or y2<=y1: continue
        x1=max(0.0,min(float(CROP),x1*scale-x0)); x2=max(0.0,min(float(CROP),x2*scale-x0))

        y1=max(0.0,min(float(CROP),y1*scale-y0)); y2=max(0.0,min(float(CROP),y2*scale-y0))

        if x2-x1<2 or y2-y1<2: continue

        cid=BDD_MAP[cat]; area=((x2-x1)*(y2-y1))/(CROP*CROP)

        size='small' if area<0.01 else ('medium' if area<0.10 else 'large')

        zone='top' if (y1+y2)/(2*CROP)<0.34 else ('bottom' if (y1+y2)/(2*CROP)>0.67 else 'middle')

        counts[cid]+=1

        features.add(f'class:{cid}')

        features.add(f'scale:{cid}:{size}')

        features.add(f'position:{cid}:{zone}')

    for cid,n in counts.items():

        band='1' if n==1 else ('2-4' if n<=4 else '5+')

        features.add(f'instances:{cid}:{band}')

    if not features: features.add('background')

    # Coarse scene descriptors are diversity proxies, not semantic scene labels.

    rgb=arr.astype(np.float32)/255.0

    gray=rgb.mean(axis=2)

    brightness=float(gray.mean()); contrast=float(gray.std())

    saturation=float((rgb.max(axis=2)-rgb.min(axis=2)).mean())

    edge=float((np.abs(np.diff(gray,axis=0)).mean()+np.abs(np.diff(gray,axis=1)).mean())*0.5)

    features.add('scene:brightness:'+('dark' if brightness<0.30 else ('bright' if brightness>0.68 else 'mid')))

    features.add('scene:contrast:'+('low' if contrast<0.16 else ('high' if contrast>0.30 else 'mid')))

    features.add('scene:saturation:'+('low' if saturation<0.12 else ('high' if saturation>0.38 else 'mid')))

    features.add('scene:edges:'+('low' if edge<0.035 else ('high' if edge>0.10 else 'mid')))

    return features,counts



def select_bdd_training_images(images, records):

    """Post-crop, rarity-aware lazy-greedy coverage. Near-duplicates are never auto-deleted."""

    import heapq

    cache_dir=DRIVE_ROOT/'training_cache'; cache_dir.mkdir(parents=True,exist_ok=True)

    cache_path=cache_dir/'bdd_adaptive_selection_v2.json'

    report_path=cache_dir/'bdd_adaptive_selection_report.json'

    label_files=sorted((RAW/'bdd').rglob('*.json'))

    signature_rows=[]

    for p in sorted(images,key=lambda q:q.name):

        st=p.stat(); signature_rows.append(f'{p.name}|{st.st_size}|{st.st_mtime_ns}')

    for p in label_files:

        st=p.stat(); signature_rows.append(f'{p.relative_to(RAW/"bdd")}|{st.st_size}|{st.st_mtime_ns}')

    signature=hashlib.sha256((BDD_SELECTION_VERSION+'|1080-center|'+'\n'.join(signature_rows)).encode()).hexdigest()

    if cache_path.exists():

        try:

            saved=json.loads(cache_path.read_text())

            by_name={p.name:p for p in images}

            chosen=[by_name[n] for n in saved['selected'] if n in by_name]

            if saved.get('signature')==signature and len(chosen)==len(saved.get('selected',[])) and chosen:

                print('Restored BDD post-crop selection v2:',len(chosen))

                print('Selection report:',json.dumps(saved['report'],indent=2))

                return chosen,saved['report']

        except Exception as exc: print('Ignoring stale BDD selection cache:',repr(exc))

    rows=[]

    for img in tqdm(images,desc='Analyze BDD post-crop coverage + scene diversity',unit='image'):

        rec=records.get(img.stem) or records.get(img.name)

        if rec is None: raise RuntimeError('Missing BDD label during selection: '+img.name)

        features,counts=bdd_postcrop_features(img,rec)

        rows.append({'path':img,'features':features,'counts':counts})

    freq=Counter(f for row in rows for f in row['features'])

    weights={}

    targets={}

    for feature,n in freq.items():

        if feature.startswith('class:'):

            family='class'; fraction=0.30; minimum=1200; weight=3.0

        elif feature.startswith('scale:'):

            family='scale'; fraction=0.35; minimum=250; weight=2.2

        elif feature.startswith('instances:'):

            family='instances'; fraction=0.30; minimum=150; weight=1.5

        elif feature.startswith('position:'):

            family='position'; fraction=0.30; minimum=200; weight=1.2

        elif feature.startswith('scene:'):

            family='scene'; fraction=0.15; minimum=100; weight=0.8

        else:

            family='background'; fraction=0.25; minimum=500; weight=1.5

        targets[feature]=min(n,max(minimum,int(math.ceil(n*fraction))))

        weights[feature]=weight

    def marginal(row,coverage):

        score=0.0

        for f in row['features']:

            target=targets[f]; deficit=max(0,target-coverage[f])

            if deficit:

                score += weights[f]*(deficit/target)/math.sqrt(max(1,freq[f]))

        return score

    # Lazy greedy: marginal gains only decrease as feature targets are filled.

    heap=[(-marginal(row,Counter()),row['path'].name,i) for i,row in enumerate(rows)]

    heapq.heapify(heap)

    coverage=Counter(); selected=[]

    while heap:

        neg_score,name,idx=heapq.heappop(heap)

        row=rows[idx]

        if all(coverage[f]>=targets[f] for f in row['features']): continue

        current=marginal(row,coverage)

        next_score=-heap[0][0] if heap else -1.0

        if current+1e-12<next_score:

            heapq.heappush(heap,(-current,name,idx))

            continue

        if current<=0: break

        selected.append(row)

        for f in row['features']: coverage[f]+=1

    if not selected: raise RuntimeError('Post-crop BDD selector produced an empty training set')

    chosen=sorted((r['path'] for r in selected),key=lambda p:p.name)

    class_instances=Counter(); scale_instances=Counter(); visible_boxes=0

    for row in selected:

        for cid,n in row['counts'].items(): class_instances[str(cid)]+=n; visible_boxes+=n

        for f in row['features']:

            if f.startswith('scale:'): scale_instances[f]+=1

    report={

        'version':BDD_SELECTION_VERSION,'input_images':len(images),

        'selected_images':len(chosen),'selection_fraction':round(len(chosen)/max(1,len(images)),4),

        'excluded_images':len(images)-len(chosen),'near_duplicate_images_auto_removed':0,

        'visible_object_instances_in_selected_images':visible_boxes,

        'selected_class_image_coverage':{str(k):int(v) for k,v in sorted(coverage.items()) if k.startswith('class:')},

        'candidate_class_instance_counts':{str(cid):int(sum(row['counts'].get(cid,0) for row in rows)) for cid in range(len(CLASSES))},
        'selected_class_instance_counts':dict(class_instances),

        'selected_scale_image_coverage':{k:int(v) for k,v in sorted(scale_instances.items())},

        'targets':{k:int(v) for k,v in sorted(targets.items())},

        'feature_frequency':{k:int(v) for k,v in sorted(freq.items())},

        'coverage':{k:int(coverage[k]) for k in sorted(targets)},

        'algorithm':'exact post-crop geometry + class/scale/instance/vertical-position + coarse visual diversity; dynamic lazy-greedy marginal coverage',

        'duplicate_policy':'No perceptual-hash deletion. Similar video frames remain eligible; only exact source duplicates may be removed by a separately verified audit.',

        'scene_features_note':'Brightness/contrast/saturation/edge bins are weak visual-diversity proxies, not semantic scene recognition.',

        'targets_policy':'Rare bins below their minimum target are retained completely; common class/scale bins use proportional coverage targets.',

        'seed':SEED

    }

    payload={'signature':signature,'selected':[p.name for p in chosen],'report':report}

    tmp=cache_path.with_suffix('.json.uploading'); tmp.write_text(json.dumps(payload,indent=2)); os.replace(tmp,cache_path)

    tmp=report_path.with_suffix('.json.uploading'); tmp.write_text(json.dumps(report,indent=2)); os.replace(tmp,report_path)

    print('BDD post-crop adaptive selection report:',json.dumps(report,indent=2))

    return chosen,report



def convert_bdd(split):

    if restore_prepared_stage('bdd',split,None): return

    imgdir=find_bdd_images(split); imgs=sorted(imgdir.glob('*.jpg'))

    if not imgs: raise RuntimeError('No BDD JPG images found')

    records=load_bdd_records(split)

    if split=='train':

        bdd_total_train_images=len(imgs)

        imgs,BDD_SELECTION_REPORT=select_bdd_training_images(imgs,records)

        print('BDD training subset selected v2:',len(imgs),'of',bdd_total_train_images)

        label_files=sorted((RAW/'bdd').rglob('*.json'))

        signature=make_stage_signature('bdd_train_'+BDD_SELECTION_VERSION,imgs+label_files,extra=[BDD_SELECTION_VERSION]+[p.name for p in imgs])

        if restore_prepared_stage('bdd','train',signature): return

        keep={p.stem for p in imgs}

        for folder in (OUT/'bdd'/'images'/'train',OUT/'bdd'/'labels'/'train'):

            if folder.exists():

                for stale in folder.iterdir():

                    if stale.is_file() and stale.stem not in keep: stale.unlink()

    else:

        print('BDD validation remains FULL:',len(imgs),'images')

        if restore_prepared_stage('bdd','val',None): return

        label_files=sorted((RAW/'bdd').rglob('*.json'))

        signature=make_stage_signature('bdd_val',imgs+label_files,extra=['full_validation'])

    missing=0; nbox=0

    for img in tqdm(imgs,desc='BDD '+split):

        dst_i=OUT/'bdd'/'images'/split/(img.stem+'.jpg')

        dst_l=OUT/'bdd'/'labels'/split/(img.stem+'.txt')

        if dst_i.exists() and dst_l.exists():

            nbox+=sum(1 for line in dst_l.read_text().splitlines() if line.strip())

            continue

        rec=records.get(img.stem) or records.get(img.name)

        if rec is None: missing+=1; continue

        boxes=[]

        for obj in bdd_objects(rec):

            cat=obj.get('category') or obj.get('name'); box=obj.get('box2d')

            if cat not in BDD_MAP or not box: continue

            try: x1,y1,x2,y2=[float(box[k]) for k in ('x1','y1','x2','y2')]

            except Exception: continue

            if x2>x1 and y2>y1: boxes.append((BDD_MAP[cat],x1,y1,x2,y2))

        nbox+=save_pair(img,split,'bdd',boxes)

    if missing: raise RuntimeError(f'{missing} BDD images have no matching labels; refusing to silently create backgrounds')

    print('BDD',split,'images',len(imgs),'boxes',nbox)

    save_prepared_stage('bdd',split,signature)

convert_bdd('train'); convert_bdd('val')

# OUC-UAV-DET intentionally disabled for this run.
# Its GitHub URL returned 404 and the official LabelMe archive/schema
# has not been verified. Do not substitute OUC-UAV-SEG here.
print('OUC-UAV-DET skipped; active sources:', SOURCES)

def source_images(source,split):
    root=OUT/source/'images'/split
    if not root.is_dir():
        print('SOURCE_IMAGE_DIR_MISSING',source,split,root)
        return []
    # Prepared stages may preserve nested paths or uppercase JPEG suffixes.
    # Search recursively and normalize suffix case instead of assuming flat *.jpg.
    images=sorted(p for p in root.rglob('*') if p.is_file() and p.suffix.lower() in ('.jpg','.jpeg','.png'))
    if not images:
        sample=[str(p.relative_to(root)) for p in list(root.rglob('*'))[:12]]
        print('SOURCE_IMAGE_SCAN_EMPTY',source,split,'root',root,'entries_sample',sample)
    return images

train_by={s:source_images(s,'train') for s in SOURCES}

val_by={s:source_images(s,'val') for s in SOURCES}

for s in SOURCES:

    if not train_by[s] or not val_by[s]: raise RuntimeError(f'Empty {s} train/val split')

    print(s,'train',len(train_by[s]),'val',len(val_by[s]))

total_unique=sum(map(len,train_by.values()))

target=max(math.ceil(len(imgs)/SOURCE_RATIO[s]) for s,imgs in train_by.items())

manifest=[]

for s,imgs in train_by.items():

    desired=max(len(imgs),round(target*SOURCE_RATIO[s]))

    manifest.extend([str(p) for p in imgs])

    manifest.extend(str(random.choice(imgs)) for _ in range(desired-len(imgs)))

random.shuffle(manifest)

TRAIN_TXT=OUT/'train_balanced.txt'; TRAIN_TXT.write_text('\n'.join(manifest)+'\n')

def write_yaml(path,train,val):

    obj={'path':str(OUT),'train':str(train),'val':str(val),'names':{i:n for i,n in enumerate(CLASSES)},'nc':len(CLASSES)}

    Path(path).write_text(yaml.safe_dump(obj,sort_keys=False))

VAL_YAMLS={}

for s in SOURCES:

    vf=OUT/f'val_{s}.txt'; vf.write_text('\n'.join(str(p) for p in val_by[s])+'\n')

    y=OUT/f'{s}.yaml'; write_yaml(y,TRAIN_TXT,vf); VAL_YAMLS[s]=str(y)

# Deterministic 50/50 validation sample without replacement for epoch-by-epoch metrics.

val_n=min(len(val_by['visdrone']),len(val_by['bdd']))

val_rng=random.Random(SEED+1)

val_manifest=[]

for s in SOURCES:

    val_manifest.extend(str(p) for p in val_rng.sample(val_by[s],val_n))

val_rng.shuffle(val_manifest)

# Use equally sized, deterministic source-specific validation samples for the epoch quality gate.

FULL_VAL_YAMLS={}

for s in SOURCES:

    full_vf=OUT/f'val_full_{s}.txt'; full_vf.write_text('\n'.join(str(p) for p in val_by[s])+'\n')

    full_y=OUT/f'{s}_full.yaml'; write_yaml(full_y,TRAIN_TXT,full_vf); FULL_VAL_YAMLS[s]=str(full_y)

# Keep complete source splits for final reporting; quality-gate YAMLs are separate.

QUALITY_VAL_BY_SOURCE={}

for s in SOURCES:

    QUALITY_VAL_BY_SOURCE[s]=val_rng.sample(val_by[s],val_n)

    vf=OUT/f'val_{s}.txt'

    vf.write_text('\n'.join(str(p) for p in QUALITY_VAL_BY_SOURCE[s])+'\n')

    y=OUT/f'{s}.yaml'; write_yaml(y,TRAIN_TXT,vf); VAL_YAMLS[s]=str(y)

VAL_TXT=OUT/'val_balanced.txt'; VAL_TXT.write_text('\n'.join(val_manifest)+'\n')

DATA_YAML=OUT/'data.yaml'; write_yaml(DATA_YAML,TRAIN_TXT,VAL_TXT)

print('Unique train images:',total_unique,'balanced samples:',len(manifest))

print('Balanced validation samples:',len(val_manifest),'per source:',val_n,'(50/50)')

print('Full per-source validation:',{s:len(val_by[s]) for s in SOURCES},'free GB:',round(free_gb(),1))





# Persist derivative indexes/labels immediately after manifest generation.

def archive_training_indexes():

    archive=INDEX_ARCHIVE_DIR/'training_indexes_v2.zip'

    tmp=archive.with_suffix('.zip.uploading')

    members=[]

    if (OUT/'labels').exists():

        members.extend((p,p.relative_to(OUT).as_posix()) for p in (OUT/'labels').rglob('*.txt') if p.is_file())

    for p in (TRAIN_TXT,VAL_TXT,DATA_YAML,*[OUT/f'val_{s}.txt' for s in SOURCES],*[OUT/f'val_full_{s}.txt' for s in SOURCES],*[OUT/f'{s}.yaml' for s in SOURCES],*[OUT/f'{s}_full.yaml' for s in SOURCES]):

        if p.exists(): members.append((p,p.relative_to(OUT).as_posix()))

    for p in (DRIVE_ROOT/'training_cache'/'bdd_adaptive_selection_v2.json',DRIVE_ROOT/'training_cache'/'bdd_adaptive_selection_report.json'):

        if p.exists(): members.append((p,'training_cache/'+p.name))

    meta={'schema_version':2,'created_utc':datetime.now(timezone.utc).isoformat(),

          'files':[{'path':arc,'bytes':src.stat().st_size} for src,arc in members],

          'contains_images':False,'contains_graphics':False,'contains_video':False,'contains_source_archives':False}

    with zipfile.ZipFile(tmp,'w',compression=zipfile.ZIP_DEFLATED,compresslevel=1) as z:

        for src,arc in members: z.write(src,arc)

        z.writestr('manifest.json',json.dumps(meta,indent=2))

    with zipfile.ZipFile(tmp,'r') as z:

        bad=z.testzip()

        if bad: raise RuntimeError('Index archive validation failed: '+str(bad))

    os.replace(tmp,archive)

    print('TRAINING_INDEX_ARCHIVE_OK',archive,'files',len(members))

archive_training_indexes()

# CPU-safe preparation test: stop after local archives, restored files,
# balanced manifests and dataset YAMLs have all been validated.
if os.environ.get('DRONEGCS_TEST_MODE','0') == '1':
    print('TEST_MODE_PREPARATION_OK')
    print('Train samples:', len(manifest), 'balanced validation samples:', len(val_manifest))
    print('Data YAML:', DATA_YAML, 'exists:', DATA_YAML.is_file())
    print('Training indexes:', INDEX_ARCHIVE_DIR/'training_indexes_v2.zip')
    print('TRAINING_SKIPPED_TEST_MODE')
    raise SystemExit(0)


from ultralytics import YOLO
from ultralytics.models.yolo.detect import DetectionTrainer
import torch
PROJECT=str(WORK/'runs'); RUN_NAME='yolo26n_hybrid_1088'
LAST_DRIVE=DRIVE_OUT/'last.pt'; BEST_DRIVE=DRIVE_OUT/'best.pt'
RECOVERY_ARCHIVE=CHECKPOINT_ARCHIVES/'recovery_latest.zip'
RECOVERY_PREVIOUS=CHECKPOINT_ARCHIVES/'recovery_previous.zip'
SAVE_INTERVAL_SECONDS=120; _last_vds_save=0.0; _recovery_seq=0
QUALITY_MIN_EPOCH=3
QUALITY_REQUIRED_STREAK=2  # Reporting-only legacy gate; no longer stops training.
QUALITY_THRESHOLDS={'map50':0.45,'map5095':0.22,'precision':0.40,'recall':0.40}
ADAPTIVE_MIN_EPOCH=20
ADAPTIVE_PATIENCE=12
ADAPTIVE_MIN_DELTA=0.0015
ADAPTIVE_SMOOTHING_WINDOW=3
QUALITY_STATE_PATH=DRIVE_OUT/'quality_gate_state.json'
QUALITY_BEST_PATH=DRIVE_OUT/'best_quality.pt'
METRICS_DIR=DRIVE_OUT/'training_metrics'
METRICS_DIR.mkdir(parents=True,exist_ok=True)
EPOCH_METRICS_PATH=METRICS_DIR/'epoch_metrics.jsonl'
COMPACT_RESULTS_PATH=METRICS_DIR/'results.csv'
TRAINING_STATE_PATH=METRICS_DIR/'training_state.json'
_quality_streak=0
_quality_best_score=-1.0
_adaptive_bad_epochs=0
_adaptive_recent_scores=[]
_adaptive_best_smooth=-1.0
if QUALITY_STATE_PATH.exists():
    try:
        _qs=json.loads(QUALITY_STATE_PATH.read_text())
        _quality_streak=int(_qs.get('consecutive_passes',0))
        _quality_best_score=float(_qs.get('best_mean_map5095',_qs.get('best_score',-1.0)))
        # Adaptive-stop state is written both in the nested canonical object and
        # as legacy top-level aliases. Prefer the nested object, then fall back
        # to aliases. Older quality-state files predate adaptive stopping; seed
        # their history from the recorded per-source metrics instead of silently
        # treating the legacy quality streak as adaptive plateau history.
        _adaptive_saved=_qs.get('adaptive_stopping') or {}
        _adaptive_bad_epochs=int(_adaptive_saved.get('epochs_without_improvement',
            _qs.get('adaptive_bad_epochs',0)))
        _adaptive_recent_raw=_adaptive_saved.get('recent_scores',
            _qs.get('adaptive_recent_scores',[]))
        _adaptive_recent_scores=[float(x) for x in _adaptive_recent_raw
            if isinstance(x,(int,float)) and math.isfinite(float(x))][-ADAPTIVE_SMOOTHING_WINDOW:]
        _adaptive_best_smooth=float(_adaptive_saved.get('best_smoothed_score',
            _qs.get('adaptive_best_smooth',_quality_best_score)))
        if not _adaptive_recent_scores:
            source_metrics=_qs.get('source_metrics') or {}
            source_scores=[float(v['map5095']) for v in source_metrics.values()
                if isinstance(v,dict) and isinstance(v.get('map5095'),(int,float))
                and math.isfinite(float(v['map5095']))]
            if source_scores:
                _adaptive_recent_scores=[sum(source_scores)/len(source_scores)]
                _adaptive_best_smooth=max(_adaptive_best_smooth,_adaptive_recent_scores[-1])
                _adaptive_bad_epochs=0
        print('Restored quality/adaptive-stop state:',{
            'quality_streak':_quality_streak,
            'best_mean_map5095':_quality_best_score,
            'adaptive_bad_epochs':_adaptive_bad_epochs,
            'adaptive_recent_scores':_adaptive_recent_scores,
            'adaptive_best_smooth':_adaptive_best_smooth,
            'adaptive_state_format':'nested' if _adaptive_saved else ('legacy_migrated' if _adaptive_recent_scores else 'legacy_empty')
        })
    except Exception as exc: print('Ignoring invalid quality-gate state:',repr(exc))
_epoch_started_at=None

# Keep resumed runs bounded to the configured short first pass.
# Ultralytics restores the checkpoint's original epoch target, so override it explicitly.
class _PerformanceBenchmarkStop(BaseException):
    pass

performance_benchmark_state={}

class DeviceAwareTrainer(DetectionTrainer):
    def preprocess_batch(self, batch):
        # Capture the actual incoming tensor batch here. Ultralytics 8.4.90
        # does not expose the current batch as self.batch in on_train_batch_end.
        images=batch.get('img') if isinstance(batch,dict) else None
        self._last_preprocessed_batch_size=int(images.shape[0]) if images is not None else 0
        return super().preprocess_batch(batch)

    def run_callbacks(self, event):
        # Ultralytics 8.4.90 does not define trainer.batch_i. The previous
        # diagnostic callback therefore returned on every batch and never stopped.
        # Count the guaranteed on_train_batch_end events directly instead.
        super().run_callbacks(event)
        if (os.environ.get('DRONEGCS_MODE','').strip().lower() in ('resume_batch_check','resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check')
                and event == 'on_train_batch_end'):
            count=int(getattr(self,'_resume_batch_check_count',0))+1
            self._resume_batch_check_count=count
            expected_batch_size=6 if os.environ.get('DRONEGCS_MODE','').strip().lower() in ('resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check') else ACTIVE_BATCH
            actual_batch_size=int(getattr(self,'_last_preprocessed_batch_size',0))
            if actual_batch_size != expected_batch_size:
                raise RuntimeError(f'Resume diagnostic batch-size mismatch at batch {count}: expected {expected_batch_size}, got {actual_batch_size}')
            batch_check_result.setdefault('batch_sizes',[]).append(actual_batch_size)
            if count == 1:
                optimizer_states=len(self.optimizer.state)
                scaler_state=self.scaler.state_dict() if getattr(self,'scaler',None) is not None else {}
                ema_present=getattr(getattr(self,'ema',None),'ema',None) is not None
                if optimizer_states < 1 or (ACTIVE_AMP and not scaler_state) or not ema_present:
                    raise RuntimeError('First-batch state verification failed: '+str({
                        'optimizer_states':optimizer_states,
                        'scaler_state_keys':sorted(scaler_state.keys()),
                        'ema_present':ema_present,
                        'actual_batch_size':actual_batch_size}))
                batch_check_result.update({'seen':True,'batch_index':0,'completed_batches':1,
                    'actual_batch_size':actual_batch_size,'expected_batch_size':expected_batch_size,
                    'optimizer_states':optimizer_states,'scaler_state_keys':sorted(scaler_state.keys()),
                    'ema_present':ema_present})
                print('A10_RESUME_FIRST_BATCH_OK',json.dumps(batch_check_result,sort_keys=True))
            target_batches=500 if os.environ.get('DRONEGCS_MODE','').strip().lower() == 'resume_batch6_500_workers6_check' else (100 if os.environ.get('DRONEGCS_MODE','').strip().lower() == 'resume_batch6_100_check' else (10 if os.environ.get('DRONEGCS_MODE','').strip().lower() == 'resume_batch6_multi_check' else 1))
            if count == target_batches:
                batch_check_result.update({'completed_batches':count,'expected_batches':target_batches,
                    'final_optimizer_states':len(self.optimizer.state),
                    'final_scaler_state_keys':sorted(self.scaler.state_dict().keys()) if getattr(self,'scaler',None) is not None else [],
                    'final_ema_present':getattr(getattr(self,'ema',None),'ema',None) is not None})
                if batch_check_result['final_optimizer_states'] < 1 or (ACTIVE_AMP and not batch_check_result['final_scaler_state_keys']) or not batch_check_result['final_ema_present']:
                    raise RuntimeError('Resume diagnostic state became invalid during batch sequence.')
                if target_batches > 1:
                    print('A10_RESUME_MULTI_BATCH_OK',json.dumps(batch_check_result,sort_keys=True))
                raise _ResumeBatchCheckStop()

        if (os.environ.get('DRONEGCS_MODE','').strip().lower() == 'performance_benchmark'
                and event == 'on_train_batch_end'):
            count=int(getattr(self,'_benchmark_batch_count',0))+1
            self._benchmark_batch_count=count
            # Four warm-up batches are excluded. Synchronize at the measurement
            # boundaries only, so the measured interval includes normal GPU/CPU overlap.
            if count == 4:
                torch.cuda.synchronize()
                self._benchmark_started_at=time.monotonic()
                self._benchmark_cpu_started=os.times()
            elif count == 24:
                torch.cuda.synchronize()
                elapsed=max(0.001,time.monotonic()-self._benchmark_started_at)
                cpu_end=os.times()
                cpu_start=self._benchmark_cpu_started
                cpu_seconds=(cpu_end.user-cpu_start.user)+(cpu_end.system-cpu_start.system)+((cpu_end.children_user-cpu_start.children_user)+(cpu_end.children_system-cpu_start.children_system))
                performance_benchmark_state.update({
                    'seen':True,'batch':int(self.args.batch),'workers':int(self.args.workers),
                    'warmup_batches':4,'measured_batches':20,'elapsed_seconds':round(elapsed,3),
                    'images_per_second':round((20*int(self.args.batch))/elapsed,2),
                    'process_cpu_seconds_including_workers':round(cpu_seconds,3),
                    'average_cpu_cores_used':round(cpu_seconds/elapsed,2)
                })
                raise _PerformanceBenchmarkStop()

    def check_resume(self, overrides):
        super().check_resume(overrides)
        # Ultralytics 8.4.90 restores project/name/save_dir from checkpoint args,
        # but its resume override allowlist excludes project/name. The recovery
        # checkpoint was created in Colab, so leaving save_dir untouched makes
        # BaseTrainer.__init__ mkdir('/content/.../weights') on this A10 VM.
        # Pin all three output-path fields here, before BaseTrainer computes
        # self.save_dir and self.wdir. Keep the checkpoint tensors/state intact.
        mode=os.environ.get('DRONEGCS_MODE','').strip().lower()
        if mode in ('resume_batch_check','resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check'):
            diagnostic_name={'resume_batch_check':'sequence_30_batch_check','resume_batch6_check':'sequence_30_batch6_check','resume_batch6_multi_check':'sequence_30_batch6_multi_check','resume_batch6_100_check':'sequence_30_batch6_100_check','resume_batch6_500_workers6_check':'sequence_30_batch6_500_workers6_check'}[mode]
            resume_run_dir=WORK/'resume_diagnostics'/diagnostic_name
            self.args.exist_ok=False
            # Resume restores non-allowlisted checkpoint args, so enforce every
            # diagnostic-only setting after super().check_resume().
            self.args.save=False
            self.args.save_period=0
            self.args.val=False
            self.args.plots=False
            self.args.fraction=0.07 if mode == 'resume_batch6_500_workers6_check' else (0.02 if mode == 'resume_batch6_100_check' else (0.002 if mode == 'resume_batch6_multi_check' else 0.0003))
            self.args.workers=6 if mode == 'resume_batch6_500_workers6_check' else 0
            self.args.batch=6 if mode in ('resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check') else ACTIVE_BATCH
            self.args.project=str(resume_run_dir.parent)
            self.args.name=resume_run_dir.name
            self.args.epochs=1
        elif mode == 'performance_benchmark':
            # This mode is weights-only (resume=False). Preserve the explicit,
            # isolated benchmark output/epoch overrides instead of restoring
            # the recovery checkpoint's original training run metadata.
            self.args.project=str(overrides.get('project',WORK/'performance_benchmarks'))
            self.args.name=str(overrides.get('name','benchmark'))
            self.args.epochs=int(overrides.get('epochs',1))
            self.args.exist_ok=bool(overrides.get('exist_ok',False))
        else:
            resume_run_dir=Path(PROJECT)/RUN_NAME
            self.args.exist_ok=True
            # The durable epoch-4 checkpoint contains AdamW state (3 groups:
            # decay weights, no-decay weights, biases). `auto` now selects
            # MuSGD (8 groups), which is structurally incompatible. Pin the
            # original optimizer before BaseTrainer builds parameter groups.
            self.args.optimizer='AdamW'
            if mode == 'resume':
                # Explicitly retain the A10 profile passed by model.train(); the
                # recovery checkpoint may contain older batch/worker settings.
                self.args.batch=int(overrides.get('batch',ACTIVE_BATCH))
                self.args.workers=int(overrides.get('workers',ACTIVE_WORKERS))
                self.args.epochs=int(overrides.get('epochs',EPOCHS))
            self.args.project=str(resume_run_dir.parent)
            self.args.name=resume_run_dir.name
            self.args.epochs=EPOCHS
        self.args.save_dir=str(Path(self.args.project)/self.args.name)
        print('RESUME_OUTPUT_PATH_OVERRIDE',json.dumps({
            'project':self.args.project,
            'name':self.args.name,
            'save_dir':self.args.save_dir,
            'mode':mode,
            'epochs':self.args.epochs
        },sort_keys=True))
        self.args.val=False  # Source-specific quality gate owns validation on resume too.
        # The checkpoint's old Colab dataset path is expected to be gone on A10. BaseTrainer.check_resume substitutes the current
        # DATA_YAML from overrides when that old path is missing.
        if str(overrides.get('device','')).lower() == 'cpu':
            self.args.amp=False

    def resume_training(self, ckpt):
        mode=os.environ.get('DRONEGCS_MODE','').strip().lower()
        if mode in ('resume_optimizer_probe','resume_optimizer_restore_probe'):
            if ckpt is None or ckpt.get('optimizer') is None or getattr(self,'optimizer',None) is None:
                raise RuntimeError('A10 optimizer probe cannot inspect missing checkpoint/current optimizer state.')
            saved=ckpt['optimizer']
            def group_summary(groups):
                result=[]
                for index,group in enumerate(groups):
                    params=group.get('params',[])
                    result.append({
                        'index':index,
                        'parameter_count':len(params),
                        'parameter_numel':sum(int(p.numel()) for p in params) if params and hasattr(params[0],'numel') else None,
                        'lr':group.get('lr'),
                        'initial_lr':group.get('initial_lr'),
                        'weight_decay':group.get('weight_decay'),
                        'momentum':group.get('momentum'),
                        'keys':sorted(k for k in group.keys() if k != 'params')
                    })
                return result
            payload={
                'checkpoint':str(getattr(self,'resume',None)),
                'checkpoint_epoch':int(ckpt.get('epoch',-999)),
                'optimizer_type':type(self.optimizer).__name__,
                'saved_group_count':len(saved.get('param_groups',[])),
                'current_group_count':len(self.optimizer.param_groups),
                'saved_state_count':len(saved.get('state',{})),
                'current_state_count':len(self.optimizer.state),
                'saved_groups':group_summary(saved.get('param_groups',[])),
                'current_groups':group_summary(self.optimizer.param_groups),
                'scaler_present':ckpt.get('scaler') is not None,
                'ema_present':ckpt.get('ema') is not None
            }
            print('A10_OPTIMIZER_GROUP_PROBE',json.dumps(payload,sort_keys=True),flush=True)
            if mode == 'resume_optimizer_probe':
                raise SystemExit(0)
            if len(saved.get('param_groups',[])) != len(self.optimizer.param_groups):
                raise RuntimeError('Optimizer restore probe blocked: parameter-group count mismatch.')
            if [len(g.get('params',[])) for g in saved.get('param_groups',[])] != [len(g.get('params',[])) for g in self.optimizer.param_groups]:
                raise RuntimeError('Optimizer restore probe blocked: per-group parameter counts mismatch.')
            if ckpt.get('scaler') is None and self.args.amp:
                raise RuntimeError('Optimizer restore probe blocked: AMP scaler state missing.')
            self._load_checkpoint_state(ckpt)
            expected_states=len(saved.get('state',{}))
            restored_states=len(self.optimizer.state)
            if restored_states != expected_states:
                raise RuntimeError(f'Optimizer restore probe failed: expected {expected_states} states, got {restored_states}.')
            scaler_state=self.scaler.state_dict() if getattr(self,'scaler',None) is not None else {}
            if self.args.amp and not scaler_state:
                raise RuntimeError('Optimizer restore probe failed: AMP GradScaler state is empty.')
            if getattr(self,'ema',None) is None or getattr(self.ema,'ema',None) is None:
                raise RuntimeError('Optimizer restore probe failed: EMA was not restored.')
            restored_groups=[{
                'index':i,'parameter_count':len(g.get('params',[])),
                'lr':g.get('lr'),'initial_lr':g.get('initial_lr'),
                'weight_decay':g.get('weight_decay')
            } for i,g in enumerate(self.optimizer.param_groups)]
            print('A10_OPTIMIZER_STATE_RESTORE_PASS',json.dumps({
                'optimizer_type':type(self.optimizer).__name__,
                'optimizer_states_expected':expected_states,
                'optimizer_states_restored':restored_states,
                'groups_after_restore':restored_groups,
                'scaler_state_keys':sorted(scaler_state.keys()),
                'ema_present':True,'training_started':False
            },sort_keys=True),flush=True)
            raise SystemExit(0)
        # Recovery checkpoints deliberately store epoch=-1 so Ultralytics replays
        # the interrupted first epoch. Stock 8.4.90 rejects start_epoch==0 and
        # therefore cannot restore this checkpoint through its public resume path.
        if ckpt is not None and self.resume and int(ckpt.get('epoch', -1)) == -1:
            if ckpt.get('optimizer') is None:
                raise RuntimeError('Recovery checkpoint has no optimizer state; refusing unsafe resume.')
            if ckpt.get('scaler') is None and self.args.amp:
                raise RuntimeError('AMP recovery checkpoint has no GradScaler state; refusing unsafe resume.')
            if ckpt.get('best_fitness') is None:
                ckpt['best_fitness'] = 0.0
            self._load_checkpoint_state(ckpt)  # restores optimizer, scaler, EMA and best fitness
            if os.environ.get('DRONEGCS_MODE','').strip().lower() in ('resume_batch_check','resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check'):
                expected_states=len(ckpt['optimizer'].get('state',{}))
                restored_states=len(self.optimizer.state)
                if restored_states != expected_states:
                    raise RuntimeError(f'Optimizer restore mismatch: expected {expected_states} states, got {restored_states}')
                scaler_state=self.scaler.state_dict() if getattr(self,'scaler',None) is not None else {}
                if self.args.amp and not scaler_state:
                    raise RuntimeError('AMP GradScaler state was not restored.')
                if getattr(self,'ema',None) is None or getattr(self.ema,'ema',None) is None:
                    raise RuntimeError('EMA model was not restored.')
                print('A10_RESUME_STATE_RESTORE_PASS',json.dumps({
                    'optimizer_states_expected':expected_states,
                    'optimizer_states_restored':restored_states,
                    'scaler_state_keys':sorted(scaler_state.keys()),
                    'ema_present':True},sort_keys=True))
            # YOLO26 is end-to-end: reinitialize its criterion update counter at
            # the replayed epoch boundary, matching Ultralytics' normal resume path.
            if getattr(self.model, 'end2end', False):
                self.model.criterion = self.model.init_criterion()
                self.model.criterion.updates = -1
                self.model.criterion.update()
            self.start_epoch = 0
            if os.environ.get('DRONEGCS_MODE','').strip().lower() not in ('resume_batch_check','resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check'):
                print('RECOVERY_RESUME_OK: restoring optimizer/AMP/EMA state and replaying interrupted epoch 1 from its beginning.')
            else:
                print('RECOVERY_RESUME_BATCH_CHECK_READY: restored state; diagnostic stop threshold is enforced by the batch callback.')
            return
        super().resume_training(ckpt)

if DEVICE_MODE != 'A10':
    raise ValueError('Unsupported DEVICE_MODE: '+str(DEVICE_MODE))
USE_CUDA=torch.cuda.is_available()
if USE_CUDA and 'A10' not in torch.cuda.get_device_name(0):
    raise RuntimeError('Expected Tesla A10, found '+torch.cuda.get_device_name(0))
DEVICE=0 if USE_CUDA else 'cpu'
ACTIVE_BATCH=BATCH if USE_CUDA else CPU_BATCH
ACTIVE_WORKERS=WORKERS if USE_CUDA else CPU_WORKERS
ACTIVE_AMP=bool(USE_CUDA)
if USE_CUDA:
    props=torch.cuda.get_device_properties(0)
    print('CUDA GPU:',torch.cuda.get_device_name(0),'CUDA:',torch.version.cuda)
    print('GPU VRAM GB:',round(props.total_memory/1024**3,2))
    torch.cuda.reset_peak_memory_stats()
else:
    print('CUDA unavailable: recovery preflight only; no CPU training.')
print('Device:',DEVICE,'CPU cores:',os.cpu_count(),'DataLoader workers:',ACTIVE_WORKERS)
print('Training profile: imgsz=',IMGSZ,'batch=',ACTIVE_BATCH,'workers=',ACTIVE_WORKERS,'AMP=',ACTIVE_AMP,'cache=',CACHE_MODE)

def atomic_copy(src,dst):
    tmp=dst.with_name(dst.name+'.uploading')
    shutil.copy2(src,tmp)
    if tmp.stat().st_size<1_000_000 or tmp.stat().st_size!=Path(src).stat().st_size:
        tmp.unlink(missing_ok=True); raise RuntimeError('Checkpoint copy failed verification: '+str(src))
    os.replace(tmp,dst)

def validate_recovery_checkpoint_bytes(raw, source):
    import io
    try:
        ckpt=torch.load(io.BytesIO(raw),map_location='cpu',weights_only=False)
    except Exception as exc:
        raise RuntimeError('Checkpoint deserialization failed for '+str(source)+': '+repr(exc))
    if not isinstance(ckpt,dict):
        raise RuntimeError('Checkpoint root is not a dict: '+str(source))
    if int(ckpt.get('epoch',-2)) < -1:
        raise RuntimeError('Unsupported checkpoint epoch in '+str(source))
    if ckpt.get('optimizer') is None:
        raise RuntimeError('Checkpoint has no optimizer state: '+str(source))
    optimizer=ckpt['optimizer']
    if not isinstance(optimizer,dict) or not optimizer.get('state') or not optimizer.get('param_groups'):
        raise RuntimeError('Checkpoint optimizer state is empty: '+str(source))
    model=ckpt.get('ema') or ckpt.get('model')
    if model is None:
        raise RuntimeError('Checkpoint has no model/EMA weights: '+str(source))
    names=getattr(model,'names',None)
    if isinstance(names,dict):
        actual=[names.get(i) for i in range(len(CLASSES))]
    elif isinstance(names,(list,tuple)):
        actual=list(names)
    else:
        raise RuntimeError('Checkpoint has no readable class-name contract: '+str(source))
    if actual != CLASSES:
        raise RuntimeError('Checkpoint class mismatch: '+repr(actual)+' expected '+repr(CLASSES))
    version=str(ckpt.get('version',''))
    if version and version != '8.4.90':
        raise RuntimeError('Checkpoint Ultralytics version mismatch: '+version)
    if ckpt.get('scaler') is None and ACTIVE_AMP:
        raise RuntimeError('AMP checkpoint has no GradScaler state: '+str(source))
    args=ckpt.get('train_args') or {}
    if int(args.get('imgsz',-1)) != IMGSZ:
        raise RuntimeError('Checkpoint imgsz mismatch: '+repr(args.get('imgsz')))
    model_arg=str(args.get('model',''))
    model_name=Path(model_arg).name
    if model_arg != MODEL_INIT and not (model_name.startswith('last_sequence_') and model_name.endswith('.pt') or model_name in ('last_direct.pt','last.pt')):
        raise RuntimeError('Checkpoint model-init contract mismatch: '+repr(model_arg))
    return {'epoch':int(ckpt.get('epoch',-1)),'updates':int(ckpt.get('updates',0)),
            'version':version,'classes':actual,'optimizer_states':len(optimizer['state'])}

def save_compact_training_snapshot(trainer, epoch=None):
    run_dir=Path(trainer.save_dir)
    results=run_dir/'results.csv'
    row=None
    if results.is_file():
        raw=results.read_text(errors='replace')
        tmp=COMPACT_RESULTS_PATH.with_suffix('.csv.uploading')
        tmp.write_text(raw)
        os.replace(tmp,COMPACT_RESULTS_PATH)
        try:
            with results.open('r',newline='') as f:
                rows=list(csv.DictReader(f))
                if rows: row=rows[-1]
        except Exception as exc: print('Could not parse latest results.csv:',repr(exc))
    epoch_num=int(epoch if epoch is not None else int(trainer.epoch)+1)
    record={'epoch':epoch_num,'saved_utc':datetime.now(timezone.utc).isoformat(),'results':row}
    history=[]
    if EPOCH_METRICS_PATH.is_file():
        for line in EPOCH_METRICS_PATH.read_text(errors='replace').splitlines():
            try:
                old=json.loads(line)
                if int(old.get('epoch',-1))!=epoch_num: history.append(old)
            except Exception: pass
    history.append(record)
    local_history=run_dir/'epoch_metrics.jsonl'
    local_tmp=local_history.with_suffix('.jsonl.uploading')
    local_tmp.write_text(''.join(json.dumps(x,sort_keys=True)+'\n' for x in history))
    os.replace(local_tmp,local_history)
    local_tmp=EPOCH_METRICS_PATH.with_suffix('.jsonl.uploading')
    shutil.copy2(local_history,local_tmp)
    os.replace(local_tmp,EPOCH_METRICS_PATH)
    state={'run_name':RUN_NAME,'epoch':epoch_num,'total_epochs':EPOCHS,
           'saved_utc':record['saved_utc'],'device':str(DEVICE),'cuda':bool(USE_CUDA),
           'latest_metrics':row,'quality_gate':None}
    if QUALITY_STATE_PATH.is_file():
        try: state['quality_gate']=json.loads(QUALITY_STATE_PATH.read_text())
        except Exception: pass
    state_tmp=TRAINING_STATE_PATH.with_suffix('.json.uploading')
    state_tmp.write_text(json.dumps(state,indent=2,sort_keys=True))
    os.replace(state_tmp,TRAINING_STATE_PATH)
    if QUALITY_STATE_PATH.is_file():
        qtmp=METRICS_DIR/'quality_gate_state.json.uploading'
        shutil.copy2(QUALITY_STATE_PATH,qtmp)
        os.replace(qtmp,METRICS_DIR/'quality_gate_state.json')
    print('LOCAL_METRICS_SNAPSHOT_OK',epoch_num,'csv',COMPACT_RESULTS_PATH.exists(),'history_records',len(history))

def publish_recovery(trainer,force=False):
    global _last_vds_save,_recovery_seq
    now=time.monotonic()
    if not force and now-_last_vds_save<SAVE_INTERVAL_SECONDS: return
    local_weights=Path(trainer.save_dir)/'weights'
    local_last=local_weights/'last.pt'; local_best=local_weights/'best.pt'
    # Mark the checkpoint as the beginning of the interrupted epoch so resume
    # safely replays that epoch rather than skipping its unfinished batches.
    epoch_now=int(trainer.epoch)
    trainer.epoch=epoch_now-1
    try: trainer.save_model()
    finally: trainer.epoch=epoch_now
    if not local_last.is_file() or local_last.stat().st_size<1_000_000:
        raise RuntimeError('Ultralytics did not produce a valid recovery last.pt')
    atomic_copy(local_last,LAST_DRIVE)
    if local_best.is_file(): atomic_copy(local_best,BEST_DRIVE)
    _recovery_seq+=1
    members=[('last.pt',local_last),('best.pt',local_best),
             ('results.csv',Path(trainer.save_dir)/'results.csv'),
             ('args.yaml',Path(trainer.save_dir)/'args.yaml')]
    for cache_file in OUT.rglob('*.cache'):
        members.append(('dataset_cache/'+cache_file.relative_to(OUT).as_posix(),cache_file))
    meta={'schema_version':2,'kind':'periodic_recovery','sequence':_recovery_seq,
          'epoch_in_progress':epoch_now+1,'total_epochs':EPOCHS,
          'saved_utc':datetime.now(timezone.utc).isoformat(),'resume_file':'last.pt',
          'model_init':MODEL_INIT,'imgsz':IMGSZ,'classes':CLASSES,'sources':list(SOURCES),
          'optimizer_state_included':True,'resume_behavior':'restart_interrupted_epoch',
          'exact_batch_resume':False,'contains_images':False,'contains_graphics':False,'contains_video':False}
    tmp=RECOVERY_ARCHIVE.with_suffix('.zip.uploading')
    with zipfile.ZipFile(tmp,'w',compression=zipfile.ZIP_STORED) as z:
        for arc,src in members:
            if Path(src).is_file(): z.write(src,arc)
        z.writestr('manifest.json',json.dumps(meta,indent=2))
    with zipfile.ZipFile(tmp,'r') as z:
        bad=z.testzip()
        if bad or 'last.pt' not in z.namelist():
            tmp.unlink(missing_ok=True); raise RuntimeError('Recovery archive validation failed: '+str(bad))
    # Verify that the ZIP is not merely CRC-clean but contains a loadable,
    # contract-matching training checkpoint before publishing it.
    with zipfile.ZipFile(tmp,'r') as z:
        info=validate_recovery_checkpoint_bytes(z.read('last.pt'),RECOVERY_ARCHIVE.name)
        if 'optimizer_state_included' not in meta or not meta['optimizer_state_included']:
            tmp.unlink(missing_ok=True)
            raise RuntimeError('Recovery manifest does not declare optimizer state.')
    if RECOVERY_ARCHIVE.exists():
        previous_tmp=RECOVERY_PREVIOUS.with_suffix('.zip.uploading')
        try:
            shutil.copy2(RECOVERY_ARCHIVE,previous_tmp)
            with zipfile.ZipFile(previous_tmp,'r') as z:
                if z.testzip() is not None or 'last.pt' not in z.namelist():
                    raise RuntimeError('Existing latest recovery archive failed verification')
            os.replace(previous_tmp,RECOVERY_PREVIOUS)
        except Exception as exc:
            previous_tmp.unlink(missing_ok=True)
            print('RECOVERY_PREVIOUS_PRESERVED: existing latest was not promoted:',repr(exc))
    os.replace(tmp,RECOVERY_ARCHIVE)
    _last_vds_save=now
    save_compact_training_snapshot(trainer,epoch_now+1)
    # Durable VDS mirror: latest + previous checkpoint, best weights and compact metrics.
    for durable in (LAST_DRIVE,BEST_DRIVE,RECOVERY_PREVIOUS,RECOVERY_ARCHIVE,
                    EPOCH_METRICS_PATH,COMPACT_RESULTS_PATH,TRAINING_STATE_PATH,
                    QUALITY_STATE_PATH,QUALITY_BEST_PATH):
        sync_to_vds(durable)
    print('VDS_RECOVERY_OK',meta['epoch_in_progress'],'/',EPOCHS,'archive MB',round(RECOVERY_ARCHIVE.stat().st_size/1024**2,1))

def archive_scan_caches():
    files=sorted(p for p in OUT.rglob('*.cache') if p.is_file())
    if not files: return
    archive=INDEX_ARCHIVE_DIR/'ultralytics_dataset_caches.zip'
    signature=[{'path':p.relative_to(OUT).as_posix(),'bytes':p.stat().st_size,'mtime_ns':p.stat().st_mtime_ns} for p in files]
    if archive.exists():
        try:
            with zipfile.ZipFile(archive,'r') as z:
                if json.loads(z.read('manifest.json')).get('files')==signature and z.testzip() is None: return
        except Exception: pass
    tmp=archive.with_suffix('.zip.uploading')
    meta={'schema_version':1,'files':signature,'contains_images':False,'contains_graphics':False,'contains_video':False}
    with zipfile.ZipFile(tmp,'w',compression=zipfile.ZIP_DEFLATED,compresslevel=1) as z:
        for p in files: z.write(p,'dataset_cache/'+p.relative_to(OUT).as_posix())
        z.writestr('manifest.json',json.dumps(meta,indent=2))
    with zipfile.ZipFile(tmp,'r') as z:
        bad=z.testzip()
        if bad: tmp.unlink(missing_ok=True); raise RuntimeError('Scan cache validation failed: '+str(bad))
    os.replace(tmp,archive)
    print('DATASET_SCAN_CACHES_ARCHIVED',len(files))

def write_training_progress(trainer, batch_index=None):
    """Publish lightweight current-epoch progress for the HTTPS dashboard."""
    try:
        total_batches=max(1,len(trainer.train_loader))
        if batch_index is None:
            batch_index=int(getattr(trainer,'_dronegcs_progress_batch',0))
        batch_index=max(0,min(int(batch_index),total_batches))
        epoch=int(trainer.epoch)+1
        total_epochs=int(getattr(trainer.args,'epochs',EPOCHS))
        record={'epoch':epoch,'total_epochs':total_epochs,
                'batch':batch_index,'batches':total_batches,
                'percent':round(100.0*batch_index/total_batches,1),
                'updated_utc':datetime.now(timezone.utc).isoformat()}
        RUN.mkdir(parents=True,exist_ok=True)
        tmp=PROGRESS_PATH.with_suffix('.json.tmp')
        tmp.write_text(json.dumps(record,separators=(',',':')))
        os.replace(tmp,PROGRESS_PATH)
    except Exception as exc:
        # Dashboard telemetry must never interrupt a training batch.
        print('TRAINING_PROGRESS_PUBLISH_WARNING',repr(exc),flush=True)

def on_train_epoch_start(trainer):
    global _epoch_started_at
    _epoch_started_at=time.monotonic()
    trainer._dronegcs_progress_batch=0
    write_training_progress(trainer,0)
    if USE_CUDA: torch.cuda.reset_peak_memory_stats()

def on_train_epoch_end(trainer):
    elapsed=max(0.001,time.monotonic()-(_epoch_started_at or time.monotonic()))
    try: samples=len(trainer.train_loader.dataset)
    except Exception: samples=None
    speed=(samples/elapsed) if samples else None
    if USE_CUDA:
        allocated=torch.cuda.max_memory_allocated()/1024**3
        reserved=torch.cuda.max_memory_reserved()/1024**3
    else:
        allocated=reserved='n/a'
    print('EPOCH_PERF',int(trainer.epoch)+1,
          'seconds',round(elapsed,1),
          'samples',samples,
          'samples_per_sec',round(speed,2) if speed else 'n/a',
          'peak_allocated_GB',round(allocated,2) if isinstance(allocated,(int,float)) else allocated,
          'peak_reserved_GB',round(reserved,2) if isinstance(reserved,(int,float)) else reserved)

def on_batch_end(trainer):
    count=int(getattr(trainer,'_dronegcs_progress_batch',0))+1
    trainer._dronegcs_progress_batch=count
    try:
        total=max(1,len(trainer.train_loader))
    except Exception:
        total=1
    stride=max(1,total//100)
    if count==1 or count%stride==0 or count>=total:
        write_training_progress(trainer,count)
    archive_scan_caches()
    publish_recovery(trainer)

def on_epoch_save(trainer):
    global _quality_streak,_quality_best_score,_adaptive_bad_epochs,_adaptive_recent_scores,_adaptive_best_smooth
    publish_recovery(trainer,True)
    # This callback runs after the epoch checkpoint has been written.
    epoch=int(trainer.epoch)+1
    checkpoint=Path(trainer.last)
    if not checkpoint.is_file():
        print('QUALITY_GATE_SKIP: epoch checkpoint not found:',checkpoint)
        return
    gate_results={}
    gate_pass=True
    score_values=[]
    for source,yaml_path in VAL_YAMLS.items():
        metrics=YOLO(str(checkpoint)).val(data=yaml_path,imgsz=IMGSZ,plots=False,verbose=False,save_json=False)
        rd=metrics.results_dict
        values={
            'map50':float(rd.get('metrics/mAP50(B)',0.0)),
            'map5095':float(rd.get('metrics/mAP50-95(B)',0.0)),
            'precision':float(rd.get('metrics/precision(B)',0.0)),
            'recall':float(rd.get('metrics/recall(B)',0.0))
        }
        gate_results[source]=values
        score_values.append(values['map5095'])
        if any(values[k] < threshold for k,threshold in QUALITY_THRESHOLDS.items()):
            gate_pass=False
    score=sum(score_values)/len(score_values)
    if score>_quality_best_score:
        _quality_best_score=score
        atomic_copy(checkpoint,QUALITY_BEST_PATH)
        atomic_copy(checkpoint,BEST_DRIVE)
    _quality_streak=_quality_streak+1 if gate_pass and epoch>=QUALITY_MIN_EPOCH else 0
    _adaptive_recent_scores=(_adaptive_recent_scores+[score])[-ADAPTIVE_SMOOTHING_WINDOW:]
    adaptive_smooth=sum(_adaptive_recent_scores)/len(_adaptive_recent_scores)
    if adaptive_smooth >= _adaptive_best_smooth + ADAPTIVE_MIN_DELTA:
        _adaptive_best_smooth=adaptive_smooth
        _adaptive_bad_epochs=0
    else:
        _adaptive_bad_epochs+=1
    state={'epoch':epoch,'thresholds':QUALITY_THRESHOLDS,'min_epoch':QUALITY_MIN_EPOCH,
           'required_consecutive_passes':QUALITY_REQUIRED_STREAK,'consecutive_passes':_quality_streak,
           'passed_this_epoch':gate_pass,'source_metrics':gate_results,'best_mean_map5095':_quality_best_score,
           'adaptive_stopping':{'min_epoch':ADAPTIVE_MIN_EPOCH,'patience':ADAPTIVE_PATIENCE,
               'min_delta':ADAPTIVE_MIN_DELTA,'smoothing_window':ADAPTIVE_SMOOTHING_WINDOW,
               'recent_scores':_adaptive_recent_scores,'smoothed_score':adaptive_smooth,
               'best_smoothed_score':_adaptive_best_smooth,'epochs_without_improvement':_adaptive_bad_epochs},
           'adaptive_recent_scores':_adaptive_recent_scores,'adaptive_best_smooth':_adaptive_best_smooth,
           'adaptive_bad_epochs':_adaptive_bad_epochs,
           'updated_utc':datetime.now(timezone.utc).isoformat()}
    tmp=QUALITY_STATE_PATH.with_suffix('.json.uploading')
    tmp.write_text(json.dumps(state,indent=2)); os.replace(tmp,QUALITY_STATE_PATH)
    print('QUALITY_GATE',json.dumps(state,sort_keys=True))
    if _quality_streak>=QUALITY_REQUIRED_STREAK:
        print('QUALITY_THRESHOLDS_MET: reporting only; adaptive stopping remains active.')
    if epoch>=ADAPTIVE_MIN_EPOCH and _adaptive_bad_epochs>=ADAPTIVE_PATIENCE:
        atomic_copy(checkpoint,BEST_DRIVE)
        print('ADAPTIVE_EARLY_STOP: plateau detected at epoch',epoch,'of',EPOCHS,
              'best_smoothed_map5095',round(_adaptive_best_smooth,6),
              'epochs_without_improvement',_adaptive_bad_epochs)
        trainer.stop=True
    save_compact_training_snapshot(trainer,epoch)
    for durable in (BEST_DRIVE,QUALITY_BEST_PATH,QUALITY_STATE_PATH,EPOCH_METRICS_PATH,COMPACT_RESULTS_PATH,TRAINING_STATE_PATH): sync_to_vds(durable)

def find_recovery_checkpoint():
    global _recovery_seq
    candidates=[]
    for archive in (RECOVERY_ARCHIVE,RECOVERY_PREVIOUS):
        if not archive.is_file(): continue
        try:
            with zipfile.ZipFile(archive,'r') as z:
                if z.testzip() is not None or 'manifest.json' not in z.namelist():
                    raise RuntimeError('ZIP CRC/manifest check failed')
                meta=json.loads(z.read('manifest.json'))
                if meta.get('resume_file')!='last.pt' or meta.get('resume_behavior')!='restart_interrupted_epoch':
                    raise RuntimeError('Unsupported recovery manifest contract')
                if int(meta.get('total_epochs',-1)) not in (5,EPOCHS):
                    raise RuntimeError('Recovery epoch target mismatch; expected legacy 5 or current '+str(EPOCHS))
                raw=z.read('last.pt')
                details=validate_recovery_checkpoint_bytes(raw,archive.name)
                seq=int(meta.get('sequence',0))
                candidates.append((seq,str(meta.get('saved_utc','')),archive,raw,meta,details))
        except Exception as exc:
            print('RECOVERY_CANDIDATE_REJECTED',archive.name,repr(exc))
    # Prefer the highest verified sequence, not filename order or filesystem mtime.
    if candidates:
        candidates.sort(key=lambda x:(x[0],x[1]),reverse=True)
        seq,saved,archive,raw,meta,details=candidates[0]
        local_dir=WORK/'recovery'
        local_dir.mkdir(parents=True,exist_ok=True)
        local_checkpoint=local_dir/('last_sequence_'+str(seq)+'.pt')
        tmp=local_checkpoint.with_suffix('.pt.uploading')
        with open(tmp,'wb') as f: f.write(raw); f.flush(); os.fsync(f.fileno())
        validate_recovery_checkpoint_bytes(tmp.read_bytes(),local_checkpoint.name)
        os.replace(tmp,local_checkpoint)
        _recovery_seq=max(_recovery_seq,seq)
        print('RECOVERY_SELECTED',json.dumps({'archive':archive.name,'sequence':seq,
              'saved_utc':saved,'epoch_in_progress':meta.get('epoch_in_progress'),
              'checkpoint_epoch':details['epoch'],'optimizer_states':details['optimizer_states'],
              'updates':details['updates'],'local_checkpoint':str(local_checkpoint)},sort_keys=True))
        return local_checkpoint
    # A standalone last.pt is only a fallback when no verified archive exists.
    if LAST_DRIVE.is_file():
        try:
            raw=LAST_DRIVE.read_bytes()
            details=validate_recovery_checkpoint_bytes(raw,LAST_DRIVE.name)
            local_dir=WORK/'recovery'
            local_dir.mkdir(parents=True,exist_ok=True)
            local_checkpoint=local_dir/'last_direct.pt'
            tmp=local_checkpoint.with_suffix('.pt.uploading')
            with open(tmp,'wb') as f: f.write(raw); f.flush(); os.fsync(f.fileno())
            os.replace(tmp,local_checkpoint)
            print('RECOVERY_SELECTED_DIRECT',json.dumps(details,sort_keys=True))
            return local_checkpoint
        except Exception as exc:
            print('RECOVERY_DIRECT_REJECTED',repr(exc))
    recovery_artifacts=[p for p in (RECOVERY_ARCHIVE,RECOVERY_PREVIOUS,LAST_DRIVE) if p.is_file()]
    if recovery_artifacts:
        raise RuntimeError('RECOVERY ARTIFACTS EXIST BUT NONE PASSED VALIDATION; refusing fresh initialization: '+', '.join(p.name for p in recovery_artifacts))
    print('NO_VALID_RECOVERY_CHECKPOINT_FOUND; no prior checkpoint artifacts exist, fresh initialization is allowed.')
    return None

# Validate the exact dataset immediately before model initialization/training.
checked_data=yaml.safe_load(DATA_YAML.read_text())
if checked_data.get('nc')!=len(CLASSES) or list(checked_data.get('names',{}).values())!=CLASSES:
    raise RuntimeError('TRAIN BLOCKED: generated YAML class contract mismatch.')
if str(checked_data.get('train'))!=str(TRAIN_TXT) or not TRAIN_TXT.is_file():
    raise RuntimeError('TRAIN BLOCKED: YAML train path is not the balanced VisDrone+BDD manifest.')
if not checked_data.get('val') or not Path(str(checked_data['val'])).is_file():
    raise RuntimeError('TRAIN BLOCKED: YAML validation manifest is missing.')
if len(manifest)<1000 or len(manifest)%2:
    raise RuntimeError(f'TRAIN BLOCKED: unexpected balanced manifest size {len(manifest)}.')
missing_train=[p for p in manifest if not Path(p).is_file()]
if missing_train:
    raise RuntimeError(f'TRAIN BLOCKED: {len(missing_train)} training image paths are missing.')
if 'coco' in str(DATA_YAML).lower() or 'coco' in str(checked_data.get('train','')).lower():
    raise RuntimeError('TRAIN BLOCKED: COCO path detected.')
print('FRESH_TRAINING_PREFLIGHT_OK',json.dumps({'data':str(DATA_YAML),'nc':checked_data['nc'],'names':checked_data['names'],'train_images':len(manifest),'sources':SOURCES,'model_init':MODEL_INIT},sort_keys=True))

if MODEL_INIT!='yolo26n.pt':
    raise RuntimeError('TRAIN BLOCKED: unexpected pretrained initialization model.')

# Recovery selection must run before the CUDA training guard. This lets a CPU-only
# reconnect validates and identifies the durable local checkpoint without training.
# Never delete local checkpoints, metrics, or archives as part of startup.
checkpoint=find_recovery_checkpoint()
if checkpoint is None:
    raise RuntimeError('TRAIN BLOCKED: no validated previous checkpoint exists. This A10 migration is resume-only; fresh training is disabled.')

# CPU-only, no-training probe of the exact Ultralytics resume argument restoration.
# It calls the real DeviceAwareTrainer.check_resume() against the selected recovery
# checkpoint, then exits before VDS seeding, CUDA checks, model construction or fit.
DRONEGCS_MODE=os.environ.get('DRONEGCS_MODE','preflight').strip().lower()
if DRONEGCS_MODE not in ('preflight','resume','resume_path_check','resume_optimizer_probe','resume_optimizer_restore_probe','resume_batch_check','resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check','performance_benchmark'):
    raise RuntimeError('DRONEGCS_MODE must be preflight, resume_path_check, resume_optimizer_probe, resume_optimizer_restore_probe, resume_batch_check, resume_batch6_check, resume_batch6_multi_check, resume_batch6_100_check, resume_batch6_500_workers6_check, performance_benchmark or resume.')
if DRONEGCS_MODE=='resume_path_check':
    from types import SimpleNamespace
    probe=DeviceAwareTrainer.__new__(DeviceAwareTrainer)
    probe.args=SimpleNamespace(resume=str(checkpoint),data=str(DATA_YAML))
    probe.check_resume({'device':'0','data':str(DATA_YAML),'imgsz':IMGSZ,
                        'batch':BATCH,'workers':WORKERS,'cache':CACHE_MODE,
                        'val':False,'plots':False,'save_period':1})
    expected_run_dir=Path(PROJECT)/RUN_NAME
    if (Path(str(probe.args.save_dir))!=expected_run_dir or
        str(probe.args.project)!=str(PROJECT) or str(probe.args.name)!=RUN_NAME):
        raise RuntimeError('A10 resume path probe failed: '+str({
            'project':getattr(probe.args,'project',None),
            'name':getattr(probe.args,'name',None),
            'save_dir':getattr(probe.args,'save_dir',None),
            'expected':str(expected_run_dir)}))
    print('A10_RESUME_PATH_CHECK_PASS',json.dumps({
        'checkpoint':str(checkpoint),'project':str(probe.args.project),
        'name':str(probe.args.name),'save_dir':str(probe.args.save_dir),
        'cuda_training_started':False},sort_keys=True))
    raise SystemExit(0)

# Isolated throughput benchmark: reload checkpoint weights only (no optimizer resume),
# use separate in-memory trainers, stop each run after 4 warm-up + 20 measured batches,
# and never save model/checkpoint/recovery artifacts or invoke production callbacks.
if DRONEGCS_MODE=='performance_benchmark':
    if not USE_CUDA:
        raise RuntimeError('PERFORMANCE_BENCHMARK_BLOCKED: Tesla A10 CUDA is required.')
    benchmark_configs=[(3,4),(4,6),(6,6),(6,8)]
    checkpoint_sha_before=hashlib.sha256(Path(checkpoint).read_bytes()).hexdigest()
    archive_sha_before=hashlib.sha256(RECOVERY_ARCHIVE.read_bytes()).hexdigest()
    benchmark_results=[]
    for batch_size,worker_count in benchmark_configs:
        performance_benchmark_state.clear()
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()
        benchmark_model=YOLO(str(checkpoint))
        print('A10_BENCHMARK_CONFIG_START',json.dumps({
            'batch':batch_size,'workers':worker_count,'imgsz':IMGSZ,
            'warmup_batches':4,'measured_batches':20,'amp':True},sort_keys=True))
        try:
            benchmark_model.train(data=str(DATA_YAML),imgsz=IMGSZ,epochs=1,
                batch=batch_size,workers=worker_count,project=str(WORK/'performance_benchmarks'),
                name=f'b{batch_size}_w{worker_count}',exist_ok=True,fraction=0.02,
                cache=False,plots=False,seed=SEED,amp=True,device=0,
                trainer=DeviceAwareTrainer,val=False,save=False,save_period=0,resume=False)
        except _PerformanceBenchmarkStop:
            if not performance_benchmark_state.get('seen'):
                raise RuntimeError('Benchmark stop occurred before measured batches.')
        else:
            raise RuntimeError('Benchmark run did not stop at the expected 24th batch.')
        peak_allocated=torch.cuda.max_memory_allocated()/1024**3
        peak_reserved=torch.cuda.max_memory_reserved()/1024**3
        result={**performance_benchmark_state,
            'peak_allocated_gb':round(peak_allocated,2),
            'peak_reserved_gb':round(peak_reserved,2)}
        benchmark_results.append(result)
        print('A10_BENCHMARK_CONFIG_PASS',json.dumps(result,sort_keys=True))
        del benchmark_model
        torch.cuda.empty_cache()
    if hashlib.sha256(Path(checkpoint).read_bytes()).hexdigest()!=checkpoint_sha_before:
        raise RuntimeError('Benchmark changed the local recovery checkpoint.')
    if hashlib.sha256(RECOVERY_ARCHIVE.read_bytes()).hexdigest()!=archive_sha_before:
        raise RuntimeError('Benchmark changed the durable recovery archive.')
    report={'checkpoint_unchanged':True,'recovery_archive_unchanged':True,
        'configs':benchmark_results,'note':'Weights-only microbenchmark; no optimizer resume, validation, checkpoint save or production callbacks.'}
    print('A10_PERFORMANCE_BENCHMARK_PASS',json.dumps(report,sort_keys=True))
    raise SystemExit(0)

# Seed the VDS before smoke tests and real resumed training. Isolated
# recovery diagnostics are read-only and deliberately skip all remote writes.
if DRONEGCS_MODE not in ('resume_batch_check','resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check'):
    initial_backup=[RECOVERY_ARCHIVE,RECOVERY_PREVIOUS,LAST_DRIVE,BEST_DRIVE,
                    QUALITY_STATE_PATH,QUALITY_BEST_PATH,EPOCH_METRICS_PATH,
                    COMPACT_RESULTS_PATH,TRAINING_STATE_PATH]
    for durable in initial_backup:
        sync_to_vds(durable)
    print('VDS_INITIAL_RECOVERY_BACKUP_OK',RECOVERY_ARCHIVE,
          'bytes',RECOVERY_ARCHIVE.stat().st_size)
if not USE_CUDA:
    print('RECOVERY_CPU_PREFLIGHT_OK',checkpoint,
          'VDS recovery backups preserved; optimizer/model contract validated; no training started.')
    raise RuntimeError('TRAIN BLOCKED: recovery checkpoint is valid, but training/resume requires Tesla A10 CUDA.')

# First run in preflight mode: run a short isolated training smoke test from the
# recovered weights. The durable checkpoint and optimizer state remain untouched.
if DRONEGCS_MODE=='preflight':
    smoke=YOLO(str(checkpoint))
    smoke.train(data=str(DATA_YAML),imgsz=IMGSZ,epochs=1,batch=2,workers=2,
        project=str(WORK/'a10_smoke_runs'),name='resume_smoke',exist_ok=True,
        fraction=0.002,cache=False,plots=False,seed=SEED,amp=True,device=0,
        val=False,save=False)
    print('A10_RECOVERY_TRAINING_SMOKE_PASS',checkpoint)
    raise SystemExit(0)

if checkpoint is not None:
    model=YOLO(str(checkpoint))
    resume_arg=str(checkpoint)
    run_exists=True
    print('TRAIN_MODE=RECOVERY_RESUME checkpoint=',checkpoint)
else:
    model=YOLO(MODEL_INIT)
    resume_arg=False
    run_exists=False
    print('TRAIN_MODE=FRESH_INITIALIZATION model=',MODEL_INIT)

if DRONEGCS_MODE in ('resume_batch_check','resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check'):
    class _ResumeBatchCheckStop(BaseException):
        pass
    batch_check_result={'seen':False}
else:
    model.add_callback('on_train_batch_end',on_batch_end)
    model.add_callback('on_model_save',on_epoch_save)
    model.add_callback('on_train_epoch_start',on_train_epoch_start)
    model.add_callback('on_train_epoch_end',on_train_epoch_end)
# Last-moment assertion: even recovery must use the freshly validated current dataset.
assert str(TRAIN_TXT)==str(checked_data['train']) and DATA_YAML.is_file()
print('TRAIN_CALL_GUARD_OK data=',str(DATA_YAML),'train=',str(TRAIN_TXT),'images=',len(manifest),'classes=',CLASSES,
      'resume=',resume_arg if resume_arg else False)
if DRONEGCS_MODE in ('resume_batch_check','resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check'):
    diagnostic_batch=6 if DRONEGCS_MODE in ('resume_batch6_check','resume_batch6_multi_check','resume_batch6_100_check','resume_batch6_500_workers6_check') else ACTIVE_BATCH
    checkpoint_sha=hashlib.sha256(Path(checkpoint).read_bytes()).hexdigest()
    archive_sha=hashlib.sha256(RECOVERY_ARCHIVE.read_bytes()).hexdigest()
    try:
        model.train(data=str(DATA_YAML),imgsz=IMGSZ,epochs=1,batch=diagnostic_batch,workers=(6 if DRONEGCS_MODE == 'resume_batch6_500_workers6_check' else 0),
            project=str(WORK/'resume_diagnostics'),name=('sequence_30_batch6_500_workers4_check' if DRONEGCS_MODE == 'resume_batch6_500_workers6_check' else ('sequence_30_batch6_100_check' if DRONEGCS_MODE == 'resume_batch6_100_check' else ('sequence_30_batch6_multi_check' if DRONEGCS_MODE == 'resume_batch6_multi_check' else ('sequence_30_batch6_check' if diagnostic_batch==6 else 'sequence_30_batch_check')))),exist_ok=False,
            fraction=(0.07 if DRONEGCS_MODE == 'resume_batch6_500_workers6_check' else (0.02 if DRONEGCS_MODE == 'resume_batch6_100_check' else (0.002 if DRONEGCS_MODE == 'resume_batch6_multi_check' else 0.0003))),patience=1,save=False,save_period=0,
            cache=False,plots=False,seed=SEED,amp=ACTIVE_AMP,device=DEVICE,
            trainer=DeviceAwareTrainer,val=False,resume=resume_arg)
    except _ResumeBatchCheckStop:
        if not batch_check_result.get('seen'):
            raise RuntimeError('Resume diagnostic stop occurred before the requested batch sequence completed.')
        if hashlib.sha256(Path(checkpoint).read_bytes()).hexdigest()!=checkpoint_sha:
            raise RuntimeError('Local sequence 30 checkpoint changed during diagnostic.')
        if hashlib.sha256(RECOVERY_ARCHIVE.read_bytes()).hexdigest()!=archive_sha:
            raise RuntimeError('Durable recovery archive changed during diagnostic.')
        print('A10_RESUME_BATCH_CHECK_PASS',json.dumps({
            'checkpoint':str(checkpoint),'first_batch':batch_check_result,
            'checkpoint_unchanged':True,'recovery_archive_unchanged':True,
            'production_callbacks_disabled':True,'save_enabled':False,
            'completed_batches':batch_check_result.get('completed_batches'),
            'batch_sizes':batch_check_result.get('batch_sizes')},sort_keys=True))
        raise SystemExit(0)
    raise RuntimeError('Resume batch diagnostic ended without its expected stop marker; full resume is blocked.')
if DRONEGCS_MODE == 'resume_optimizer_probe':
    print('A10_OPTIMIZER_PROBE_START',json.dumps({'checkpoint':str(checkpoint),'training_started':False},sort_keys=True),flush=True)
    model.train(data=str(DATA_YAML),imgsz=IMGSZ,epochs=EPOCHS,batch=ACTIVE_BATCH,workers=ACTIVE_WORKERS,
        project=PROJECT,name=RUN_NAME,exist_ok=True,patience=0,save=False,save_period=0,
        cache=CACHE_MODE,plots=False,seed=SEED,amp=ACTIVE_AMP,device=DEVICE,trainer=DeviceAwareTrainer,val=False,
        resume=resume_arg)
    raise RuntimeError('Optimizer probe unexpectedly returned without intercepting resume_training; training is blocked.')

train_result=model.train(data=str(DATA_YAML),imgsz=IMGSZ,epochs=EPOCHS,batch=ACTIVE_BATCH,workers=ACTIVE_WORKERS,
    project=PROJECT,name=RUN_NAME,exist_ok=run_exists,patience=0,save=True,save_period=1,
    cache=CACHE_MODE,plots=False,seed=SEED,amp=ACTIVE_AMP,device=DEVICE,trainer=DeviceAwareTrainer,val=False,
    resume=resume_arg)
BEST=Path(PROJECT)/RUN_NAME/'weights'/'best.pt'
if QUALITY_BEST_PATH.is_file():
    try:
        validate_recovery_checkpoint_bytes(QUALITY_BEST_PATH.read_bytes(),QUALITY_BEST_PATH.name)
        BEST=QUALITY_BEST_PATH
    except Exception as exc:
        print('QUALITY_BEST_REJECTED',repr(exc))
if not BEST.is_file() and BEST_DRIVE.is_file():
    try:
        validate_recovery_checkpoint_bytes(BEST_DRIVE.read_bytes(),BEST_DRIVE.name)
        BEST=BEST_DRIVE
    except Exception as exc:
        print('BEST_CHECKPOINT_REJECTED',repr(exc))
assert BEST.is_file(),'No validated local best checkpoint is available.'
print('Best checkpoint:',BEST)

# Final reporting uses every image in each source validation split.
# The per-epoch quality gate above intentionally uses balanced 548+548 samples;
# this final pass evaluates the full 548 VisDrone + 10,000 BDD validation sets.
FULL_VALIDATION_PATH=DRIVE_OUT/'full_validation_metrics.json'
full_validation={'checkpoint':str(BEST),'imgsz':IMGSZ,'sources':{},'updated_utc':datetime.now(timezone.utc).isoformat()}
final_validator=YOLO(str(BEST))
for source,yaml_path in FULL_VAL_YAMLS.items():
    metrics=final_validator.val(data=yaml_path,imgsz=IMGSZ,plots=False,verbose=False,save_json=False)
    rd=metrics.results_dict
    full_validation['sources'][source]={
        'images':len(val_by[source]),
        'map50':float(rd.get('metrics/mAP50(B)',0.0)),
        'map5095':float(rd.get('metrics/mAP50-95(B)',0.0)),
        'precision':float(rd.get('metrics/precision(B)',0.0)),
        'recall':float(rd.get('metrics/recall(B)',0.0))
    }
full_validation_tmp=FULL_VALIDATION_PATH.with_suffix('.json.uploading')
full_validation_tmp.write_text(json.dumps(full_validation,indent=2))
os.replace(full_validation_tmp,FULL_VALIDATION_PATH)
print('FULL_VALIDATION_RESULTS',json.dumps(full_validation,sort_keys=True))

# Publish final model files and a compact, self-contained results bundle to the VDS.
RUN_DIR=Path(PROJECT)/RUN_NAME
LOCAL_LAST=RUN_DIR/'weights'/'last.pt'
if BEST.is_file() and BEST.resolve()!=BEST_DRIVE.resolve(): atomic_copy(BEST,BEST_DRIVE)
if LOCAL_LAST.is_file(): atomic_copy(LOCAL_LAST,LAST_DRIVE)
final_csv=RUN_DIR/'results.csv'
if final_csv.is_file():
    tmp=METRICS_DIR/'results_final.csv.uploading'; shutil.copy2(final_csv,tmp); os.replace(tmp,METRICS_DIR/'results_final.csv')
final_args=RUN_DIR/'args.yaml'
if final_args.is_file():
    tmp=METRICS_DIR/'args.yaml.uploading'; shutil.copy2(final_args,tmp); os.replace(tmp,METRICS_DIR/'args.yaml')
if QUALITY_STATE_PATH.is_file():
    tmp=METRICS_DIR/'quality_gate_state.json.uploading'; shutil.copy2(QUALITY_STATE_PATH,tmp); os.replace(tmp,METRICS_DIR/'quality_gate_state.json')
if final_csv.is_file():
    try:
        import pandas as pd
        import matplotlib.pyplot as plt
        frame=pd.read_csv(final_csv)
        cols=[c for c in frame.columns if any(k in c.lower() for k in ('loss','map50','map95','precision','recall'))]
        if cols:
            fig,ax=plt.subplots(figsize=(11,6))
            for col in cols: ax.plot(frame.index+1,frame[col],label=col)
            ax.set_xlabel('Epoch'); ax.set_ylabel('Metric / loss'); ax.grid(True,alpha=.25); ax.legend(fontsize=7,ncol=2)
            fig.tight_layout(); fig.savefig(METRICS_DIR/'training_curves.png',dpi=130); plt.close(fig)
    except Exception as exc: print('Training curve generation skipped:',repr(exc))
final_meta={'schema_version':1,'run_name':RUN_NAME,'completed_utc':datetime.now(timezone.utc).isoformat(),
            'best_checkpoint':str(BEST_DRIVE),'last_checkpoint':str(LAST_DRIVE),
            'imgsz':IMGSZ,'classes':CLASSES,'epochs_requested':EPOCHS,'device':str(DEVICE),
            'cuda':bool(USE_CUDA),'quality_gate_state':str(QUALITY_STATE_PATH)}
meta_tmp=METRICS_DIR/'final_manifest.json.uploading'; meta_tmp.write_text(json.dumps(final_meta,indent=2)); os.replace(meta_tmp,METRICS_DIR/'final_manifest.json')
final_bundle=METRICS_DIR/'training_results_final.zip'
bundle_tmp=final_bundle.with_suffix('.zip.uploading')
with zipfile.ZipFile(bundle_tmp,'w',compression=zipfile.ZIP_DEFLATED,compresslevel=3) as z:
    for p in METRICS_DIR.iterdir():
        if p.is_file() and p!=bundle_tmp and not p.name.endswith('.uploading') and p.name!='training_results_final.zip': z.write(p,p.name)
    for name in ('args.yaml','results.csv'):
        p=RUN_DIR/name
        if p.is_file(): z.write(p,'run/'+name)
with zipfile.ZipFile(bundle_tmp,'r') as z:
    bad=z.testzip()
    if bad: bundle_tmp.unlink(missing_ok=True); raise RuntimeError('Final results bundle CRC failure: '+bad)
os.replace(bundle_tmp,final_bundle)
for durable in (BEST_DRIVE,LAST_DRIVE,QUALITY_STATE_PATH,EPOCH_METRICS_PATH,
                COMPACT_RESULTS_PATH,TRAINING_STATE_PATH,METRICS_DIR/'results_final.csv',
                METRICS_DIR/'args.yaml',METRICS_DIR/'final_manifest.json',final_bundle,
                METRICS_DIR/'training_curves.png'):
    sync_to_vds(durable)
print('FINAL_VDS_RESULTS_OK',final_bundle,'best',BEST_DRIVE.exists(),'last',LAST_DRIVE.exists(),'metrics',COMPACT_RESULTS_PATH.exists())