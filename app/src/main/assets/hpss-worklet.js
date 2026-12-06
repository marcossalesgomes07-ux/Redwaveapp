/* RedWave HPSS v2: remove percussao (batida) e isola a voz em tempo real.
   - harmonico = mediana no tempo; percussivo = mediana na frequencia (mascara Wiener)
   - limitador de ataque por bin: o que sobe rapido demais (caixa, palma) e atenuado
   - trabalho dividido em 4 etapas (uma por bloco de 128 amostras) para nao travar o audio */
function HpssCore(sr){
  var N=2048,H=512,B=N/2+1,T=11,F=15,i,bits=11;
  this.sr=sr;this.N=N;this.H=H;this.Q=H/4;this.B=B;this.T=T;this.F=F;
  this.win=new Float32Array(N);
  for(i=0;i<N;i++)this.win[i]=0.5-0.5*Math.cos(2*Math.PI*i/N);
  var s2=0;for(i=0;i<N;i+=H)s2+=this.win[i]*this.win[i];
  this.scale=1/s2;
  this.rev=new Uint16Array(N);
  for(i=1;i<N;i++)this.rev[i]=(this.rev[i>>1]>>1)|((i&1)<<(bits-1));
  this.ct=new Float64Array(N/2);this.st=new Float64Array(N/2);
  for(i=0;i<N/2;i++){this.ct[i]=Math.cos(2*Math.PI*i/N);this.st[i]=Math.sin(2*Math.PI*i/N)}
  this.ring=[new Float32Array(N),new Float32Array(N)];
  this.acc=[new Float32Array(N),new Float32Array(N)];
  this.fifo=[new Float32Array(2*N),new Float32Array(2*N)];
  this.re=[new Float64Array(N),new Float64Array(N)];
  this.im=[new Float64Array(N),new Float64Array(N)];
  this.hist=new Float32Array(T*B);
  this.mag=new Float32Array(B);this.hm=new Float32Array(B);this.hd=new Float32Array(B);
  this.pm=new Float32Array(B);this.pg=new Float32Array(B);this.band=new Float32Array(B);
  this.gain=new Float32Array(B);this.g0=new Float32Array(B);this.ga=new Float32Array(B);this.tr=new Float32Array(B);
  this.tmp=new Float32Array(32);
  this.mode=0;this.pw=1;this.pa=0;this.lo=0;this.hi=0;this.kmax=B;
  this.reset();this.buildBand();
}
HpssCore.prototype.reset=function(){
  var c;
  for(c=0;c<2;c++){this.ring[c].fill(0);this.acc[c].fill(0);this.fifo[c].fill(0)}
  this.hist.fill(0);this.pg.fill(0);this.tr.fill(0);this.first=true;
  this.w=0;this.cnt=0;this.fr=0;this.fw=this.H+512;this.hp=0;this.next=0;
};
HpssCore.prototype.buildBand=function(){
  var B=this.B,k,f,a,b,lo=this.lo,hi=this.hi,sr=this.sr,N=this.N;
  var ss=function(x){x=x<0?0:x>1?1:x;return x*x*(3-2*x)};
  for(k=0;k<B;k++){
    f=k*sr/N;a=1;b=1;
    if(lo>0)a=ss((f-lo*0.75)/(lo*0.5));
    if(hi>0)b=1-ss((f-hi*0.8)/(hi*0.45));
    this.band[k]=a*b;
  }
  this.kmax=hi>0?Math.min(B,Math.ceil(hi*1.3*N/sr)+1):B;
};
HpssCore.prototype.configure=function(m){
  if(m.mode>0&&this.mode===0)this.reset();
  this.mode=m.mode|0;this.pw=m.pw;this.pa=m.pa||0;
  if(m.lo!==this.lo||m.hi!==this.hi){this.lo=m.lo||0;this.hi=m.hi||0;this.buildBand()}
};
HpssCore.prototype.fft=function(re,im,inv){
  var n=this.N,rev=this.rev,ct=this.ct,st=this.st,i,j,k,size,half,step,a,b,tr,ti,wr,wi,t;
  for(i=0;i<n;i++){j=rev[i];if(j>i){t=re[i];re[i]=re[j];re[j]=t;t=im[i];im[i]=im[j];im[j]=t}}
  for(size=2;size<=n;size<<=1){
    half=size>>1;step=n/size;
    for(i=0;i<n;i+=size){
      for(j=0,k=0;j<half;j++,k+=step){
        wr=ct[k];wi=inv?st[k]:-st[k];a=i+j;b=a+half;
        tr=re[b]*wr-im[b]*wi;ti=re[b]*wi+im[b]*wr;
        re[b]=re[a]-tr;im[b]=im[a]-ti;re[a]+=tr;im[a]+=ti;
      }
    }
  }
  if(inv){for(i=0;i<n;i++){re[i]/=n;im[i]/=n}}
};
HpssCore.prototype.med=function(n){
  var a=this.tmp,i,j,v;
  for(i=1;i<n;i++){v=a[i];j=i-1;while(j>=0&&a[j]>v){a[j+1]=a[j];j--}a[j+1]=v}
  return a[n>>1];
};
/* etapa 0: janela + FFT direta */
HpssCore.prototype.s0=function(){
  var N=this.N,c,n,idx,v,re,im,mid=this.mode===2,C=mid?1:2,win=this.win,r0=this.ring[0],r1=this.ring[1];
  this.fmid=mid;this.fC=C;this.fk=this.kmax;this.fpw=this.pw;this.fpa=this.pa;
  for(c=0;c<C;c++){
    re=this.re[c];im=this.im[c];
    for(n=0;n<N;n++){
      idx=(this.w+n)&(N-1);
      v=mid?0.5*(r0[idx]+r1[idx]):this.ring[c][idx];
      re[n]=v*win[n];im[n]=0;
    }
    this.fft(re,im,false);
  }
};
/* etapa 1: magnitudes, historico, harmonico (mediana no tempo), limitador de ataque */
HpssCore.prototype.s1=function(){
  var B=this.B,T=this.T,C=this.fC,kmax=this.fk,k,c,t,m,hm=this.hm,hd=this.hd,hist=this.hist,mag=this.mag,tmp=this.tmp,a2,tr=this.tr,pa=this.fpa,r;
  for(k=0;k<B;k++){
    m=0;for(c=0;c<C;c++)m+=Math.sqrt(this.re[c][k]*this.re[c][k]+this.im[c][k]*this.im[c][k]);
    mag[k]=m/C;
  }
  hist.set(mag,this.hp*B);this.hp=(this.hp+1)%T;
  for(k=0;k<kmax;k++){
    for(t=0;t<T;t++)tmp[t]=hist[t*B+k];
    hm[k]=this.med(T);
  }
  for(k=0;k<kmax;k++){
    a2=hm[k];
    if(k>0&&hm[k-1]>a2)a2=hm[k-1];if(k>1&&hm[k-2]>a2)a2=hm[k-2];
    if(k+1<kmax&&hm[k+1]>a2)a2=hm[k+1];if(k+2<kmax&&hm[k+2]>a2)a2=hm[k+2];
    hd[k]=a2;
  }
  if(this.first){tr.set(mag);this.first=false}
  for(k=0;k<kmax;k++){
    t=tr[k]*1.5;if(t>mag[k])t=mag[k];tr[k]=t;
    r=t/(mag[k]+1e-9);
    this.ga[k]=pa===0?1:pa===1?r:Math.pow(r,pa);
  }
};
/* etapa 2: percussivo (mediana na frequencia) e ganhos */
HpssCore.prototype.s2=function(){
  var B=this.B,F=this.F,hf=F>>1,kmax=this.fk,pw=this.fpw,k,j,idx,h,p,h2,p2,g,tmp=this.tmp,mag=this.mag,g0=this.g0;
  for(k=0;k<kmax;k++){
    for(j=-hf;j<=hf;j++){idx=k+j;idx=idx<0?0:idx>=B?B-1:idx;tmp[j+hf]=mag[idx]}
    this.pm[k]=this.med(F);
  }
  for(k=0;k<B;k++){
    if(k>=kmax){g=0}
    else{
      h=this.hd[k];p=this.pm[k];h2=h*h;p2=p*p;
      g=h2/(h2+p2+1e-20);
      g=pw===0?1:pw===1?g:pw===2?g*g:Math.pow(g,pw);
      g*=this.band[k]*this.ga[k];
    }
    g0[k]=g;
  }
  for(k=0;k<B;k++){  /* suaviza em frequencia e tempo (menos "chiado" de mascara) */
    g=(g0[k>0?k-1:0]+2*g0[k]+g0[k<B-1?k+1:B-1])*0.25;
    g=this.pg[k]*0.35+g*0.65;this.pg[k]=g;this.gain[k]=g;
  }
};
/* etapa 3: aplica ganho, FFT inversa, soma sobreposta, entrega H amostras */
HpssCore.prototype.s3=function(){
  var N=this.N,H=this.H,B=this.B,C=this.fC,c,k,n,re,im,acc,gn=this.gain,win=this.win,sc=this.scale;
  for(c=0;c<C;c++){
    re=this.re[c];im=this.im[c];
    for(k=0;k<B;k++){re[k]*=gn[k];im[k]*=gn[k]}
    for(k=1;k<N/2;k++){re[N-k]*=gn[k];im[N-k]*=gn[k]}
    this.fft(re,im,true);
    acc=this.acc[c];
    for(n=0;n<N;n++)acc[n]+=re[n]*win[n]*sc;
  }
  var fm=2*N-1,fw=this.fw,o0=this.acc[0],o1=C===1?this.acc[0]:this.acc[1];
  for(n=0;n<H;n++){this.fifo[0][(fw+n)&fm]=o0[n];this.fifo[1][(fw+n)&fm]=o1[n]}
  this.fw=(fw+H)&fm;
  for(c=0;c<C;c++){this.acc[c].copyWithin(0,H);this.acc[c].fill(0,N-H)}
};
HpssCore.prototype.stage=function(s){
  if(s!==this.next)return;
  if(s===0)this.s0();else if(s===1)this.s1();else if(s===2)this.s2();else this.s3();
  this.next=(s+1)&3;
};
HpssCore.prototype.process=function(inL,inR,outL,outR,len){
  var N=this.N,H=this.H,Q=this.Q,fm=2*N-1,r0=this.ring[0],r1=this.ring[1],f0=this.fifo[0],f1=this.fifo[1],i;
  for(i=0;i<len;i++){
    r0[this.w]=inL[i];r1[this.w]=inR[i];this.w=(this.w+1)&(N-1);
    outL[i]=f0[this.fr];outR[i]=f1[this.fr];this.fr=(this.fr+1)&fm;
    if(++this.cnt===H)this.cnt=0;
    if((this.cnt&(Q-1))===0)this.stage(this.cnt/Q);
  }
};

registerProcessor('hpss',class extends AudioWorkletProcessor{
  constructor(){super();this.c=new HpssCore(sampleRate);this.z=new Float32Array(128);
    this.port.onmessage=function(e){this.c.configure(e.data)}.bind(this)}
  process(i,o){
    var a=i[0],b=o[0];
    if(!b||!b.length||!this.c.mode||!a||!a.length)return true;
    var l=a[0],r=a.length>1?a[1]:a[0];
    this.c.process(l,r,b[0],b.length>1?b[1]:this.z,l.length);
    return true;
  }
});
