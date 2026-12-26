package org.voany.android.sms;

import android.content.*;
import android.app.*;
import android.os.Build;
import android.util.Log;
import org.voany.android.ims.*;
import org.voany.android.sip.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** SMS over the current IMS security association; independent of voice dialogs. */
public final class SmsSession implements Closeable {
    private final Context context;
    private final ImsRegistration registration;
    private final int subscription;
    private final String defaultSmsc;
    private final String simPsiSmsc;
    private final SmsStore store;
    private final ExecutorService sender=Executors.newSingleThreadExecutor(),receiver=Executors.newSingleThreadExecutor(),acknowledger=Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    private final Map<Integer,Pending> pending=new HashMap<>();
    private final Map<Integer,Long> retired=new HashMap<>();
    private int reference=new java.security.SecureRandom().nextInt(256);
    private volatile boolean closed;
    private static final class Pending {
        final long message;final int part;volatile boolean complete;
        Pending(long message,int part){this.message=message;this.part=part;}
    }
    public SmsSession(Context c,ImsRegistration registration,int subscription,String smsc){
        this(c,registration,subscription,smsc,"");
    }
    public SmsSession(Context c,ImsRegistration registration,int subscription,String smsc,String psiSmsc){
        context=c.getApplicationContext();this.registration=registration;this.subscription=subscription;defaultSmsc=smsc;simPsiSmsc=psiSmsc==null ? "" : psiSmsc.trim();store=SmsStore.get(c);
    }
    public static String gateway(String value){
        if(value==null || !value.matches("(?:sips?|tel):[^\\s<>\"\\\\]+"))throw new IllegalArgumentException("Enter a SIP or tel URI for SMSC / IP-SM-GW");return value;
    }
    /** Extract a numeric E.164 / dialable user address from a tel:, sip:, or sips: URI. */
    public static String numericFromUri(String uri){
        if(uri==null)return null;
        String s=uri.trim();
        if(s.isEmpty())return null;
        String candidate;
        if(s.regionMatches(true,0,"tel:",0,4)){
            candidate=s.substring(4);
            int semi=candidate.indexOf(';');
            if(semi>=0)candidate=candidate.substring(0,semi);
        }else if(s.regionMatches(true,0,"sip:",0,4) || s.regionMatches(true,0,"sips:",0,5)){
            int colon=s.indexOf(':');
            int at=s.indexOf('@',colon+1);
            if(at<0)return null;
            candidate=s.substring(colon+1,at);
            int semi=candidate.indexOf(';');
            if(semi>=0)candidate=candidate.substring(0,semi);
        }else{
            return null;
        }
        candidate=candidate.replaceAll("[\\s\\-.()]","");
        return candidate.matches("\\+?[0-9]{1,20}") ? candidate : null;
    }
    private SharedPreferences preferences(){return context.getSharedPreferences("voany",Context.MODE_PRIVATE);}
    private void ready(){if(closed || !registration.isRegistered())throw new IllegalStateException("Register IMS before sending SMS");}
    public void send(String destination,String text,boolean deliveryReport,LongConsumer success,Consumer<String> failure){
        SmsCodec.number(destination);
        ready();sender.execute(()->{
            long id=-1;int attempted=0;List<SmsCodec.Part> parts=Collections.emptyList();
            try{
                ready();
                String customGateway=preferences().getString("smsGateway."+subscription,"").trim();
                String rawOverride=preferences().getString("smsc."+subscription,"").trim();
                String smsc;
                if(!rawOverride.isEmpty()){
                    smsc=org.voany.android.SimUserService.parseSmscAddress(rawOverride);
                    if(smsc==null)throw new IllegalArgumentException("Invalid IMS SMSC Override; enter digits with optional leading +");
                }else{
                    smsc=org.voany.android.SimUserService.parseSmscAddress(defaultSmsc);
                    if(smsc==null){
                        try{
                            if(org.voany.android.SimBridge.isConnected()){
                                smsc=org.voany.android.SimUserService.parseSmscAddress(
                                        org.voany.android.SimBridge.get().getSim(subscription).getString("smsc",""));
                            }
                        }catch(Exception ignored){}
                    }
                    if(smsc==null)smsc=numericFromUri(customGateway);
                    if(smsc==null)smsc=numericFromUri(simPsiSmsc);
                    if(smsc==null)throw new IllegalStateException("SIM SMSC unavailable; set IMS SMSC Override in Advanced settings");
                }
                smsc=SmsCodec.number(smsc);
                String domain=registration.identity().domain;
                // 3GPP TS 24.341 Section 5.3.1.2: prefer custom gateway > SIM EF_PSISMSC > sip:<smsc>@<domain>
                String target=!customGateway.isEmpty() ? customGateway
                        : (!simPsiSmsc.isEmpty() ? simPsiSmsc : "sip:"+smsc+"@"+domain);
                gateway(target);
                SipTransport smsTransport=registration.transport();
                int concat=new java.security.SecureRandom().nextInt(256);
                int count=SmsCodec.submit(destination,text,concat,0,deliveryReport).size();
                parts=SmsCodec.submit(destination,text,concat,store.reserveReferences(subscription,count),deliveryReport);
                id=store.outgoing(subscription,destination,text,parts);success.accept(id);
                for(SmsCodec.Part part:parts){
                    ready();Pending p=new Pending(id,part.index);int ref=allocate(p);
                    attempted=part.index;
                    try{
                        byte[] rpData=SmsCodec.data(ref,smsc,part.tpdu);
                        SipMessage response=SipTransaction.exchange(smsTransport,requestOn(smsTransport,target,rpData,null));
                        // Single 3GPP fallback: if sip:<smsc>@<domain> is rejected (501/404/488), try ;user=phone once.
                        if((response.status()==501 || response.status()==404 || response.status()==488)
                                && customGateway.isEmpty() && simPsiSmsc.isEmpty() && part.index==1){
                            String altTarget="sip:"+smsc+"@"+domain+";user=phone";
                            SipMessage retry=SipTransaction.exchange(smsTransport,requestOn(smsTransport,altTarget,rpData,null));
                            if(retry.status()==200 || retry.status()==202){
                                response=retry;target=altTarget;
                                Log.i("VoAnySms","MO MESSAGE succeeded with ;user=phone");
                            }
                        }
                        if(response.status()!=200 && response.status()!=202){
                            String diag=describeRejection(response,target,smsTransport);
                            Log.w("VoAnySms","MO MESSAGE rejected / "+diag);
                            String reason=response.status()==501
                                    ? "SIP 501 (carrier IMS does not allow MO SMS over IP)"
                                    : "SIP "+response.status();
                            if(!p.complete)finish(ref,p,SmsStore.FAILED,reason);
                            throw new IOException("SMS MESSAGE rejected: "+reason);
                        }
                        if(!p.complete)store.part(id,part.index,SmsStore.WAITING,"SIP "+response.status()+"; awaiting RP-ACK");
                        timer.schedule(()->finish(ref,p,SmsStore.UNKNOWN,"RP acknowledgement timed out"),120,TimeUnit.SECONDS);
                        Log.i("VoAnySms","MO MESSAGE SIP "+response.status()+" / part "+part.index+" of "+parts.size());
                    }catch(Exception e){finish(ref,p,SmsStore.UNKNOWN,"No final confirmation: "+e.getClass().getSimpleName());throw e;}
                }
            }catch(Exception e){
                if(id>=0)for(SmsCodec.Part part:parts)store.part(id,part.index,part.index>attempted ? SmsStore.FAILED : SmsStore.UNKNOWN,part.index>attempted ? "Not sent: preceding segment failed" : "Sending interrupted; confirmation may still arrive");
                failure.accept(e instanceof IllegalArgumentException || e instanceof IllegalStateException || e instanceof IOException ? e.getMessage() : e.getClass().getSimpleName());
            }
        });
    }
    private synchronized int allocate(Pending p){
        if(closed)throw new IllegalStateException("IMS SMS disconnected");
        retired.entrySet().removeIf(e->System.nanoTime()>=e.getValue());
        for(int i=0;i<256;i++){int next=(reference++)&255;if(!pending.containsKey(next) && !retired.containsKey(next)){pending.put(next,p);return next;}}
        throw new IllegalStateException("SMS reference window full; wait before sending again");
    }
    private synchronized void finish(int ref,Pending p,String state,String detail){
        if(pending.get(ref)!=p || p.complete)return;
        store.part(p.message,p.part,state,detail);p.complete=true;pending.remove(ref);retired.put(ref,System.nanoTime()+300_000_000_000L);
        Log.i("VoAnySms","RP result / "+state);
    }
    public boolean receive(SipMessage message,SipTransport channel)throws IOException {
        if(message.status()!=0 || !message.startLine.startsWith("MESSAGE "))return false;
        if(message.first("Call-ID")==null || message.first("Via")==null || message.first("From")==null || message.first("To")==null || message.first("CSeq")==null || !message.first("CSeq").matches("[0-9]+\\s+MESSAGE")){channel.send(ImsSecurity.dialogReply(message,400));return true;}
        String type=message.first("Content-Type"),encoding=message.first("Content-Encoding");
        if(type==null || !type.split(";",2)[0].trim().equalsIgnoreCase("application/vnd.3gpp.sms") || (encoding!=null && !encoding.equalsIgnoreCase("identity"))){channel.send(ImsSecurity.dialogReply(message,415));return true;}
        if(closed){channel.send(ImsSecurity.dialogReply(message,480));return true;}
        try{receiver.execute(()->process(message,channel));}catch(RejectedExecutionException e){channel.send(ImsSecurity.dialogReply(message,480));}
        return true;
    }
    private void process(SipMessage request,SipTransport channel){
        boolean replied=false;
        try{
            if(closed){channel.send(ImsSecurity.dialogReply(request,480));return;}
            SmsCodec.Rp rp=SmsCodec.parseRp(request.body);
            if(rp.type==3 || rp.type==5){
                synchronized(this){Pending p=pending.get(rp.reference);if(p!=null){if(rp.type==3 && rp.tpdu.length>0)try{store.submitTime(p.message,p.part,SmsCodec.submitTime(rp.tpdu));}catch(IllegalArgumentException e){Log.i("VoAnySms","RP-ACK contains unsupported submit report");}finish(rp.reference,p,rp.type==3 ? SmsStore.ACCEPTED : SmsStore.FAILED,rp.type==3 ? "RP-ACK" : "RP-ERROR cause "+rp.cause);}}
                channel.send(ImsSecurity.dialogReply(request,200));return;
            }
            if(rp.type!=1){channel.send(ImsSecurity.dialogReply(request,400));return;}
            // 3GPP TS 24.341 Section 5.3.1.3: reply to P-Asserted-Identity (fallback to From).
            String target=replyTarget(request);byte[] response;long received=-1;
            try{
                SmsCodec.Deliver deliver=SmsCodec.deliver(rp.tpdu);
                if(deliver.statusReport)store.statusReport(subscription,deliver,rp.tpdu);else received=store.receive(subscription,deliver,rp.tpdu);
                response=SmsCodec.ack(rp.reference);
            }catch(IllegalArgumentException e){response=SmsCodec.error(rp.reference,95);Log.i("VoAnySms","MT TPDU rejected: "+e.getMessage());}
            // Persist before confirming reception. The SIP transaction and RP transaction are distinct.
            channel.send(ImsSecurity.dialogReply(request,200));replied=true;
            if(received>=0)notifyMessage();
            final byte[] body=response;acknowledger.execute(()->{
                try{ready();SipMessage result=SipTransaction.exchange(registration.transport(),request(target,body,request.first("Call-ID")));Log.i("VoAnySms","MT RP reply / SIP "+result.status());}
                catch(Exception e){Log.i("VoAnySms","MT RP reply not confirmed: "+e.getClass().getSimpleName());}
            });
        }catch(IllegalArgumentException e){try{if(!replied)channel.send(ImsSecurity.dialogReply(request,400));}catch(IOException ignored){}}
        catch(Exception e){Log.i("VoAnySms","Receive failed: "+e.getClass().getSimpleName());try{if(!replied)channel.send(ImsSecurity.dialogReply(request,500));}catch(IOException ignored){}}
    }
    private String replyTarget(SipMessage request){
        for(String pai:request.values("P-Asserted-Identity")){
            try{return fromUri(pai);}catch(IllegalArgumentException ignored){}
        }
        return fromUri(request.first("From"));
    }
    private String fromUri(String value){
        if(value==null)throw new IllegalArgumentException("MESSAGE missing From");int left=value.indexOf('<'),right=value.indexOf('>');
        String uri=left>=0 && right>left ? value.substring(left+1,right) : value.split(";",2)[0].trim();
        if(uri.startsWith("tel:"))uri="sip:"+SmsCodec.number(uri.substring(4))+"@"+registration.identity().domain+";user=phone";
        return gateway(uri);
    }
    public SipMessage request(String target,byte[] body,String replyTo){
        return requestOn(registration.transport(),target,body,replyTo);
    }
    private SipMessage requestOn(SipTransport transport,String target,byte[] body,String replyTo){
        ready();gateway(target);
        InetSocketAddress local=transport instanceof SipSecurityTransport ? ((SipSecurityTransport)transport).contactLocal()
                : (registration.transport() instanceof SipSecurityTransport ? ((SipSecurityTransport)registration.transport()).contactLocal() : transport.local());
        String host=local.getAddress().getHostAddress();if(host.contains(":"))host="["+host+"]";
        String identity=registration.identity().impu;
        for(String associated:registration.result().associatedUris){java.util.regex.Matcher m=java.util.regex.Pattern.compile("<(sip:[^>]+)>").matcher(associated);if(m.find()){identity=m.group(1);break;}}
        List<SipMessage.Header> h=new ArrayList<>();
        add(h,"Via","SIP/2.0/"+transport.protocol()+" "+host+":"+local.getPort()+";branch=z9hG4bK"+UUID.randomUUID().toString().replace("-","")+";rport");
        add(h,"Max-Forwards","70");add(h,"From","<"+identity+">;tag="+UUID.randomUUID().toString().replace("-",""));add(h,"To","<"+target+">");
        add(h,"Call-ID",UUID.randomUUID().toString());add(h,"CSeq","1 MESSAGE");
        for(String route:registration.result().serviceRoutes)add(h,"Route",route);
        add(h,"P-Preferred-Identity","<"+identity+">");add(h,"P-Access-Network-Info",registration.accessNetworkInfo());
        add(h,"Content-Type","application/vnd.3gpp.sms");
        SipTransport secSource=transport instanceof SipSecurityTransport ? transport : registration.transport();
        if(secSource instanceof SipSecurityTransport){String verify=((SipSecurityTransport)secSource).securityVerify();if(verify!=null){add(h,"Security-Verify",verify);add(h,"Supported","sec-agree");add(h,"Require","sec-agree");add(h,"Proxy-Require","sec-agree");}}
        if(replyTo!=null)add(h,"In-Reply-To",replyTo);
        add(h,"User-Agent","VoAny/0.2");return new SipMessage("MESSAGE "+target+" SIP/2.0",h,body);
    }
    private String describeRejection(SipMessage response,String target,SipTransport tr){
        StringBuilder sb=new StringBuilder(sanitize(response.startLine));
        sb.append(" [").append(tr.protocol()).append("]");
        for(SipMessage.Header hdr:response.headers){
            String k=hdr.name;
            if("Call-ID".equalsIgnoreCase(k) || "CSeq".equalsIgnoreCase(k) || "Content-Length".equalsIgnoreCase(k))continue;
            sb.append(" | ").append(k).append("=").append(sanitize(hdr.value));
        }
        sb.append(" | target=").append(sanitize(target)).append(" | routes=").append(registration.result().serviceRoutes.size());
        return sb.toString();
    }
    private static String sanitize(String value){
        if(value==null)return "";
        return value.replaceAll("[\\r\\n]+"," ").replaceAll("\\+?[0-9]{6,}","[num]").trim();
    }
    private static void add(List<SipMessage.Header> h,String key,String value){h.add(new SipMessage.Header(key,value));}
    private void notifyMessage(){
        try{
            if(Build.VERSION.SDK_INT>=33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return;
            NotificationManager nm=context.getSystemService(NotificationManager.class);nm.createNotificationChannel(new NotificationChannel("voany.sms","IMS messages",NotificationManager.IMPORTANCE_DEFAULT));
            Intent intent=context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());if(intent==null)return;intent.putExtra("voanyTab","Messages");
            PendingIntent open=PendingIntent.getActivity(context,502,intent,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
            nm.notify(502,new Notification.Builder(context,"voany.sms").setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle("New IMS message").setContentText("Open VoAny to read").setContentIntent(open).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE).build());
        }catch(Exception e){Log.i("VoAnySms","Message notification unavailable");}
    }
    public synchronized void close(){
        if(closed)return;closed=true;
        for(Pending p:pending.values()){store.part(p.message,p.part,SmsStore.UNKNOWN,"IMS disconnected before confirmation");p.complete=true;}pending.clear();
        sender.shutdownNow();receiver.shutdownNow();acknowledger.shutdownNow();timer.shutdownNow();
    }
}
