const http=require('http'),fs=require('fs'),path=require('path');
const dir=__dirname;
http.createServer((req,res)=>{
  let p=req.url==='/'?'/_preview.html':req.url.split('?')[0];
  const f=path.join(dir,p);
  fs.readFile(f,(e,d)=>{
    if(e){res.writeHead(404);return res.end('nf');}
    const ext=path.extname(f);
    res.writeHead(200,{'Content-Type':ext==='.html'?'text/html':'text/plain'});
    res.end(d);
  });
}).listen(4599,()=>console.log('up on 4599'));
