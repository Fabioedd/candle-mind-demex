package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import org.luaj.vm2.Globals
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.lib.jse.JsePlatform

data class LuaDecision(val type: SignalType, val confidence: Int, val reason: String)

class LuaStrategyEngine {
    companion object {
        const val DEFAULT_SCRIPT = """
local M = {}
local function ema(v,p)
 if #v==0 then return 0 end
 if #v<p then return v[#v] end
 local s=0; for i=1,p do s=s+v[i] end
 local x=s/p; local k=2/(p+1)
 for i=p+1,#v do x=(v[i]-x)*k+x end
 return x
end
local function rsi(v,p)
 if #v<p+1 then return 50 end
 local g,l=0,0
 for i=2,p+1 do local d=v[i]-v[i-1]; if d>0 then g=g+d else l=l-d end end
 g,l=g/p,l/p
 for i=p+2,#v do local d=v[i]-v[i-1]; g=(g*(p-1)+math.max(d,0))/p; l=(l*(p-1)+math.max(-d,0))/p end
 if l==0 then return 100 end
 return 100-100/(1+g/l)
end
local function adx(c,p)
 if #c<p*2+1 then return 0 end
 local tr,up,down={},{},{}
 for i=2,#c do
  local u=c[i].high-c[i-1].high; local d=c[i-1].low-c[i].low
  tr[#tr+1]=math.max(c[i].high-c[i].low,math.max(math.abs(c[i].high-c[i-1].close),math.abs(c[i].low-c[i-1].close)))
  up[#up+1]=(u>d and u>0) and u or 0; down[#down+1]=(d>u and d>0) and d or 0
 end
 local st,sp,sm=0,0,0
 for i=1,p do st=st+tr[i]; sp=sp+up[i]; sm=sm+down[i] end
 local dx={}
 local function add()
  if st<=0 then dx[#dx+1]=0; return end
  local a,b=100*sp/st,100*sm/st; local z=a+b
  dx[#dx+1]=z>0 and 100*math.abs(a-b)/z or 0
 end
 add()
 for i=p+1,#tr do st=st-st/p+tr[i]; sp=sp-sp/p+up[i]; sm=sm-sm/p+down[i]; add() end
 if #dx<p then return 0 end
 local x=0; for i=1,p do x=x+dx[i] end; x=x/p
 for i=p+1,#dx do x=(x*(p-1)+dx[i])/p end
 return math.max(0,math.min(100,x))
end
local function slope(v)
 local first=math.max(1,#v-4); local n=#v-first+1
 if n<2 then return 0 end
 local xm,ym=(n-1)/2,0; for i=first,#v do ym=ym+v[i] end; ym=ym/n
 local a,b=0,0
 for j=0,n-1 do a=a+(j-xm)*(v[first+j]-ym); b=b+(j-xm)*(j-xm) end
 return b~=0 and a/b or 0
end
local function good(c)
 local r=c.high-c.low; if r<=0 then return false end
 local body=math.abs(c.close-c.open)
 return body/r*100>=25 and body/r*100<=85 and (c.high-math.max(c.open,c.close))/r*100<40 and (math.min(c.open,c.close)-c.low)/r*100<40
end
function M.analyze(c)
 if #c<210 then return {signal="NONE",confidence=0,reason="Histórico insuficiente"} end
 local v,e9s={},{}
 for i=1,#c do
  v[i]=c[i].close
  if i>#c-20 then local part={}; for j=1,i do part[j]=v[j] end; e9s[#e9s+1]=ema(part,9) end
 end
 local e9,e20,e50,e200=ema(v,9),ema(v,20),ema(v,50),ema(v,200)
 local r,a=rsi(v,14),adx(c,14); local sl=slope(e9s); local z=c[#c]
 if not good(z) or r<20 or r>80 or a<32 then return {signal="NONE",confidence=0,reason="Filtro de qualidade, RSI ou ADX"} end
 local call=e50>e200 and z.close>e200 and z.close>z.open
 local put=e50<e200 and z.close<e200 and z.close<=z.open
 if not call and not put then return {signal="NONE",confidence=0,reason="Tendência ou vela sem confirmação"} end
 local score=25
 if (call and e9>e20) or (put and e9<e20) then score=score+15 end
 if (call and z.close>e9) or (put and z.close<e9) then score=score+10 end
 if (call and r>=50 and r<=68) or (put and r>=32 and r<=50) then score=score+15 elseif r>=35 and r<=75 then score=score+10 else score=score+5 end
 if a>=40 then score=score+15 elseif a>=32 then score=score+12 end
 if good(z) then score=score+10 end
 if (call and z.close>z.open) or (put and z.close<=z.open) then score=score+5 end
 if (call and sl>0) or (put and sl<0) then score=score+5 end
 if score<70 then return {signal="NONE",confidence=0,reason="Confluência abaixo de 70/100"} end
 return {signal=call and "CALL" or "PUT",confidence=score,reason="EMA50/200 alinhadas | RSI "..math.floor(r).." | ADX "..math.floor(a)}
end
return M
"""
    }

    fun analyze(script: String, candles: List<Candle>, onRejected: (String) -> Unit = {}): LuaDecision? {
        require(script.isNotBlank()) { "O script Lua está vazio." }
        require(script.length <= 50_000) { "O script Lua excede 50 KB." }
        require(candles.size >= 210) { "São necessários pelo menos 210 candles M5." }
        val globals: Globals = JsePlatform.standardGlobals()
        globals.set("io", LuaValue.NIL)
        globals.set("os", LuaValue.NIL)
        globals.set("luajava", LuaValue.NIL)
        globals.set("package", LuaValue.NIL)
        globals.set("debug", LuaValue.NIL)
        val candleTable = LuaTable()
        candles.takeLast(300).forEachIndexed { index, candle ->
            val item = LuaTable()
            item.set("open", LuaValue.valueOf(candle.open))
            item.set("high", LuaValue.valueOf(candle.high))
            item.set("low", LuaValue.valueOf(candle.low))
            item.set("close", LuaValue.valueOf(candle.close))
            item.set("timestamp", LuaValue.valueOf(candle.timestamp.toDouble()))
            candleTable.set(index + 1, item)
        }
        val returned = globals.load(script, "demex-strategy").call()
        val moduleFunction = if (returned.istable()) returned.get("analyze") else LuaValue.NIL
        val analyze = if (moduleFunction.isfunction()) moduleFunction else globals.get("analyze")
        require(analyze.isfunction()) {
            "O script deve retornar uma tabela com analyze(candles) ou declarar function analyze(candles)."
        }
        val result = analyze.call(candleTable)
        require(result.istable()) { "analyze(candles) precisa retornar uma tabela." }
        val raw = result.get("signal").optjstring("NONE").uppercase()
        val type = when (raw) {
            "CALL", "BUY", "COMPRA" -> SignalType.BUY
            "PUT", "SELL", "VENDA" -> SignalType.SELL
            else -> SignalType.NONE
        }
        val rejectionReason = result.get("reason").optjstring("Script retornou NONE sem explicar o motivo.")
        if (type == SignalType.NONE) {
            onRejected(rejectionReason)
            return null
        }
        val confidence = result.get("confidence").optint(0).coerceIn(0, 100)
        if (confidence <= 0) {
            onRejected("Confiança retornada pelo script é zero ou inválida: $rejectionReason")
            return null
        }
        return LuaDecision(type, confidence, result.get("reason").optjstring("Sinal confirmado pelo script Lua"))
    }

    fun combine(candles: List<Candle>, primaryScript: String, primaryEnabled: Boolean,
        secondaryScript: String, secondaryEnabled: Boolean,
        onRejected: (String) -> Unit = {}): LuaDecision? {
        if (!primaryEnabled && !secondaryEnabled) {
            onRejected("Nenhum script está ativado.")
            return null
        }
        val first = if (primaryEnabled) analyze(primaryScript, candles) {
            onRejected("Script 1: $it")
        } ?: return null else null
        val second = if (secondaryEnabled) analyze(secondaryScript, candles) {
            onRejected("Script 2: $it")
        } ?: return null else null
        if (first != null && second != null && first.type != second.type) {
            onRejected("Scripts discordam: Script 1=${first.type}; Script 2=${second.type}.")
            return null
        }
        val selected = first ?: second ?: return null
        val confidence = if (first != null && second != null) minOf(first.confidence, second.confidence) else selected.confidence
        val reason = if (first != null && second != null)
            "Script 1 + Script 2 confirmaram ${if (selected.type == SignalType.BUY) "CALL" else "PUT"} | ${first.reason} | ${second.reason}"
        else selected.reason
        return selected.copy(confidence = confidence, reason = reason)
    }
}
