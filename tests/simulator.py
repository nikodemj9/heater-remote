"""A simulated CX3120, using the encryption of the real philips-airctrl library.

    pip install aiocoap pycryptodomex
    pip install --no-deps philips-airctrl==1.6.1
    python tests/simulator.py [normal|push|long|noinfo|drop|purifier] [port]

It listens on 127.0.0.1. In the Android emulator the app finds it by itself (as 10.0.2.2).
On the same computer: python heater.py --check --host 127.0.0.1

normal    answers status requests and sends a reading every 5 seconds
push      sends its status only after something is written (some firmware does this)
long      sends a status that needs several packets
noinfo    does not answer the identity request
drop      refuses the first command
purifier  a different Philips product, which must not be controlled
"""
import asyncio, json, sys
from philips_airctrl.coap.encryption import EncryptionContext
import aiocoap, aiocoap.resource as R
from aiocoap import Message, CONTENT
MODE = sys.argv[1] if len(sys.argv) > 1 else "normal"
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 5683
st = {"D03102":1,"D0310A":3,"D0310C":66,"D03224":187,"D0310E":21,"D0320F":0,"D0313F":66,
      "D01S05":"AC3420" if MODE=="purifier" else "CX3120","D01S12":"0.3.9","DeviceId":"abc","StatusType":"status","D03182":0,"D03110":0,"D03211":0}
if MODE=="long": st["pad"]="x"*1500
enc = EncryptionContext(); enc.set_client_key("00000010")
rx = EncryptionContext(); last=[0]; writes=[]; dropped=[0]
def cipher(): return enc.encrypt(json.dumps({"state":{"reported":st}})).encode()
class Status(R.ObservableResource):
    def __init__(s): super().__init__(); s.ev=asyncio.Event()
    async def render_get(s, req):
        if MODE=="push" and req.opt.observe is not None and not s.ev.is_set():
            await s.ev.wait()
        s.ev.clear() if MODE=="push" else None
        return Message(code=CONTENT, payload=cipher())
    def push(s): s.ev.set(); s.updated_state()
status=Status()
class Sync(R.Resource):
    async def render_post(s, req):
        assert len(req.payload)==8; last[0]=0xFFFFFFFD if MODE=="wrap" else 0x1000
        return Message(payload=b"%08X"%last[0])
class Info(R.Resource):
    async def render_get(s, req):
        if MODE=="noinfo": await asyncio.sleep(3600)
        return Message(payload=json.dumps({"modelid":st["D01S05"],"name":"sim"}).encode())
class Control(R.Resource):
    async def render_post(s, req):
        text=req.payload.decode()
        if MODE=="drop" and dropped[0]<1:
            dropped[0]+=1; return Message(payload=b'{"status":"failed"}')
        n=int(text[:8],16)
        if n!=(last[0]+1)&0xffffffff: print("BADKEY",hex(n),hex(last[0]),flush=True); return Message(payload=b'{"status":"failed"}')
        last[0]=n
        d=json.loads(rx.decrypt(text))["state"]["desired"]
        assert d.pop("CommandType")=="app"; d.pop("DeviceId"); d.pop("EnduserId")
        if "D03110" in d: st["D03211"]=max(d["D03110"]-1,0)*60
        if d.get("D03102")==0: st["D03110"]=st["D03211"]=0
        print("WRITE",json.dumps(d),flush=True); st.update(d)
        st["D0313F"]=0 if st["D0310C"]==-127 else (-16 if st["D0310C"]==0 and st["D03224"]>=st["D0310E"]*10 else (65 if st["D0310C"]==0 else st["D0310C"]))
        asyncio.get_running_loop().call_later(0.1,status.push)
        return Message(payload=b'{"status":"success"}')
async def main():
    root=R.Site()
    for n,r in (("status",status),("sync",Sync()),("info",Info()),("control",Control())): root.add_resource(["sys","dev",n],r)
    await aiocoap.Context.create_server_context(root,bind=("127.0.0.1",PORT),transports=["simplesocketserver"])
    print("UP",flush=True)
    while True:
        await asyncio.sleep(5); st["D03224"]+=1
        if MODE!="push": status.push()
asyncio.run(main())
