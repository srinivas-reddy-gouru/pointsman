import unittest,tempfile,pathlib,tarfile,io,hashlib,json
from unittest.mock import patch
import build
class RecipeControls(unittest.TestCase):
 def test_checksum_accepts_only_exact_download(self):
  with tempfile.TemporaryDirectory() as d:
   p=pathlib.Path(d)/'download'
   def write(*a,**k):p.write_bytes(b'expected source')
   with patch.object(build,'run',write):
    build.download('https://example.invalid/source',p,hashlib.sha256(b'expected source').hexdigest())
    with self.assertRaises(AssertionError):build.download('https://example.invalid/source',p,'0'*64)
 def test_archive_traversal_is_refused(self):
  for name in ['root/../../outside','/absolute']:
   with tempfile.TemporaryDirectory() as d:
    p=pathlib.Path(d);a=p/'a.tar'
    with tarfile.open(a,'w') as t:
     m=tarfile.TarInfo(name);m.size=1;t.addfile(m,io.BytesIO(b'x'))
    with self.assertRaises(AssertionError):build.unpack(a,p/'out')
    self.assertFalse((p/'outside').exists())
 def test_archive_link_escape_is_refused(self):
  with tempfile.TemporaryDirectory() as d:
   p=pathlib.Path(d);a=p/'a.tar'
   with tarfile.open(a,'w') as t:
    m=tarfile.TarInfo('root/link');m.type=tarfile.SYMTYPE;m.linkname='../../outside';t.addfile(m)
   with self.assertRaises(tarfile.FilterError):build.unpack(a,p/'out')
 def test_safe_archive_preserves_source(self):
  with tempfile.TemporaryDirectory() as d:
   p=pathlib.Path(d);a=p/'a.tar'
   with tarfile.open(a,'w') as t:
    m=tarfile.TarInfo('root/source');m.size=4;t.addfile(m,io.BytesIO(b'good'))
   build.unpack(a,p/'out');self.assertEqual((p/'out/source').read_bytes(),b'good')
 def test_pins_and_recipe_bind_both_binaries(self):
  p=json.loads((build.R/'pins.json').read_text());self.assertEqual(set(p['binaries']),{'prometheus','promtool'})
  self.assertTrue(all(len(x)==64 for x in p['binaries'].values()))
  text=(build.R/'Dockerfile').read_text();self.assertIn('FROM '+p['base'],text);self.assertIn('FROM '+p['builder'],text)
  self.assertIn('/out/prometheus /bin/prometheus',text);self.assertIn('/out/promtool /bin/promtool',text)
if __name__=='__main__':unittest.main()
