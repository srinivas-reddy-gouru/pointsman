import hashlib,importlib.util,io,json,tarfile,unittest
from pathlib import Path
spec=importlib.util.spec_from_file_location('local_verify',Path(__file__).resolve().parents[1]/'local_image_verify.py')
m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)

def archive(entries):
 b=io.BytesIO()
 with tarfile.open(fileobj=b,mode='w') as t:
  for name,data in entries:
   ti=tarfile.TarInfo(name);ti.size=len(data);t.addfile(ti,io.BytesIO(data))
 b.seek(0);return b

class LocalContentTests(unittest.TestCase):
 def test_valid_complete_graph(self):
  layer=b'actual layer';ld='sha256:'+hashlib.sha256(layer).hexdigest()
  raw=json.dumps({'layers':[{'digest':ld,'size':len(layer)}]}).encode();d='sha256:'+hashlib.sha256(raw).hexdigest()
  b,s=m.read_archive(archive([('blobs/sha256/'+ld[7:],layer),('blobs/sha256/'+d[7:],raw)]))
  self.assertEqual(m.verify_graph(d,b,s),2)
 def test_changed_blob_refused(self):
  with self.assertRaises(ValueError):m.read_archive(archive([('blobs/sha256/'+'0'*64,b'changed')]))
 def test_duplicate_blob_refused(self):
  data=b'x';entry=('blobs/sha256/'+hashlib.sha256(data).hexdigest(),data)
  with self.assertRaises(ValueError):m.read_archive(archive([entry,entry]))
 def test_missing_layer_refused(self):
  raw=json.dumps({'layers':[{'digest':'sha256:'+'0'*64,'size':3}]}).encode();d='sha256:'+hashlib.sha256(raw).hexdigest()
  b,s=m.read_archive(archive([('blobs/sha256/'+d[7:],raw)]))
  with self.assertRaises(ValueError):m.verify_graph(d,b,s)
 def test_wrong_descriptor_size_refused(self):
  data=b'x';d='sha256:'+hashlib.sha256(data).hexdigest()
  raw=json.dumps({'layers':[{'digest':d,'size':2}]}).encode();root='sha256:'+hashlib.sha256(raw).hexdigest()
  b,s=m.read_archive(archive([('blobs/sha256/'+d[7:],data),('blobs/sha256/'+root[7:],raw)]))
  with self.assertRaises(ValueError):m.verify_graph(root,b,s)
