# Proxy Server — real Chromium rendering for ESP32

Run on a Pi / PC / phone on same WiFi. Uses headless Chromium-Lite (Track A) via Puppeteer.

```js
// npm i puppeteer-core express
const express=require('express'), puppeteer=require('puppeteer-core');
const app=express(); let page;
(async()=>{ const b=await puppeteer.launch({executablePath:'/usr/bin/chromium',args:['--no-sandbox']});
  page=await b.newPage(); await page.setViewport({width:800,height:480}); })();
app.get('/go', async(req,res)=>{ await page.goto(req.query.url,{waitUntil:'networkidle2',timeout:20000});
  res.type('jpg').send(await page.screenshot({type:'jpeg',quality:60})); });
app.get('/tap', async(req,res)=>{ await page.mouse.click(+req.query.x,+req.query.y);
  res.type('jpg').send(await page.screenshot({type:'jpeg',quality:60})); });
app.listen(3000);
```
ESP32: GET `http://<proxy-ip>:3000/go?url=https://...` -> display JPEG. Tap -> `/tap?x=&y=`.
That's it. No account, no cloud needed.
