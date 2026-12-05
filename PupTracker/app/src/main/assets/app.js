const $=s=>document.querySelector(s);
const todayISO=()=>new Date(Date.now()-new Date().getTimezoneOffset()*60000).toISOString().slice(0,16);
const defaultTasks=[
 {id:1,title:"Morning routine",due:todayISO().slice(0,10)+"T08:00",points:10,note:"Start the day gently.",repeat:"daily",done:false},
 {id:2,title:"Tidy your space",due:todayISO().slice(0,10)+"T17:30",points:15,note:"A little progress is enough.",repeat:"none",done:false},
 {id:3,title:"Evening check-in",due:todayISO().slice(0,10)+"T20:00",points:10,note:"Share how the day went.",repeat:"daily",done:false}
];
let tasks=JSON.parse(localStorage.getItem("pup_tasks")||"null")||defaultTasks;
let settings=JSON.parse(localStorage.getItem("pup_settings")||'{"name":"Pup","clicker":true,"notifications":true}');
let earned=Number(localStorage.getItem("pup_points")||0);
let editingTaskId=null;
const save=()=>{localStorage.setItem("pup_tasks",JSON.stringify(tasks));localStorage.setItem("pup_points",earned)};
const esc=s=>String(s).replace(/[&<>"']/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));
function nativeNotify(task){
  if(!settings.notifications || !window.AndroidBridge || !task || task.done)return;
  const when=new Date(task.due).getTime();
  if(Number.isFinite(when)&&when>Date.now()) window.AndroidBridge.scheduleReminder(String(task.id),task.title,when);
}
function repeatLabel(value){return value==="daily"?"Daily":value==="weekly"?"Weekly":""}
function render(){
 const done=tasks.filter(t=>t.done).length,total=tasks.length,open=total-done;
 $("#greeting").textContent=`Welcome, ${settings.name||"pup"}!`;
 $("#done-count").textContent=done;$("#total-count").textContent=total;
 $("#progress-bar").style.width=(total?done/total*100:0)+"%";
 $("#progress-label").textContent=total&&done===total?"All tasks complete — well done!":`${open} ${open===1?"task":"tasks"} left to go`;
 $("#stat-done").textContent=done;$("#stat-points").textContent=earned;$("#stat-open").textContent=open;
 $("#task-list").innerHTML=tasks.length?tasks.slice().sort((a,b)=>a.due.localeCompare(b.due)).map(t=>`
 <article class="task ${t.done?"done":""}">
 <input class="task-check" type="checkbox" data-id="${t.id}" ${t.done?"checked":""} aria-label="Mark ${esc(t.title)} complete">
 <div class="task-main"><div class="task-title">${esc(t.title)}${repeatLabel(t.repeat)?`<span class="task-repeat">${repeatLabel(t.repeat)}</span>`:""}</div><div class="task-meta">${new Date(t.due).toLocaleString([], {weekday:"short",month:"short",day:"numeric",hour:"numeric",minute:"2-digit"})}${t.note?" · "+esc(t.note):""}</div></div>
 <span class="points">+${t.points} pts</span>
 <div class="task-actions"><button class="task-action" data-edit="${t.id}" aria-label="Edit task">Edit</button><button class="task-action delete" data-delete="${t.id}" aria-label="Delete task">×</button></div>
 </article>`).join(""):`<div class="empty">🐾 No tasks yet. Add a small goal to get started!</div>`;
}
function toast(msg){const el=$("#toast");el.textContent=msg;el.classList.add("show");setTimeout(()=>el.classList.remove("show"),1900)}
function clicker(){if(!settings.clicker)return;try{const ctx=new(window.AudioContext||window.webkitAudioContext)();const osc=ctx.createOscillator(),gain=ctx.createGain();osc.frequency.value=1450;gain.gain.setValueAtTime(.08,ctx.currentTime);gain.gain.exponentialRampToValueAtTime(.001,ctx.currentTime+.09);osc.connect(gain);gain.connect(ctx.destination);osc.start();osc.stop(ctx.currentTime+.09)}catch{}}
function nextOccurrence(task){
 const next={...task,id:Date.now()+Math.floor(Math.random()*1000),done:false};
 const d=new Date(task.due);
 if(task.repeat==="daily")d.setDate(d.getDate()+1);
 else if(task.repeat==="weekly")d.setDate(d.getDate()+7);
 else return null;
 next.due=d.getFullYear()+"-"+String(d.getMonth()+1).padStart(2,"0")+"-"+String(d.getDate()).padStart(2,"0")+"T"+String(d.getHours()).padStart(2,"0")+":"+String(d.getMinutes()).padStart(2,"0");
 return next;
}
function openTaskDialog(task=null){
 editingTaskId=task?task.id:null;
 $("#task-title").value=task?.title||"";
 $("#task-due").value=task?.due||todayISO();
 $("#task-points").value=task?.points??10;
 $("#task-repeat").value=task?.repeat||"none";
 $("#task-note").value=task?.note||"";
 $("#save-task").textContent=task?"Save changes":"Add task";
 $("#task-dialog").showModal();
}
document.addEventListener("click",e=>{
 const tab=e.target.closest("[data-tab]");if(tab){document.querySelectorAll(".tab").forEach(x=>x.classList.toggle("active",x===tab));document.querySelectorAll(".view").forEach(x=>x.classList.toggle("active",x.id===tab.dataset.tab))}
 const edit=e.target.closest("[data-edit]");if(edit){const t=tasks.find(x=>x.id==edit.dataset.edit);if(t)openTaskDialog(t)}
 const del=e.target.closest("[data-delete]");if(del){const t=tasks.find(x=>x.id==del.dataset.delete);if(t&&confirm(`Delete "${t.title}"?`)){tasks=tasks.filter(x=>x.id!==t.id);if(window.AndroidBridge)window.AndroidBridge.cancelReminder(String(t.id));save();render();toast("Task removed")}}
});
$("#task-list").addEventListener("change",e=>{
 if(!e.target.matches(".task-check"))return;
 const t=tasks.find(x=>x.id==e.target.dataset.id);if(!t)return;
 t.done=e.target.checked;
 if(t.done){
   earned+=Number(t.points)||0;clicker();
   if(window.AndroidBridge)window.AndroidBridge.cancelReminder(String(t.id));
   const next=nextOccurrence(t);if(next){tasks.push(next);nativeNotify(next)}
   toast(next?"Completed! Your next routine is scheduled 🐾":"Good job! Task completed 🐾");
 }else{earned=Math.max(0,earned-(Number(t.points)||0));nativeNotify(t);toast("Task reopened")}
 save();render();
});
$("#add-task-open").onclick=()=>openTaskDialog();
$("#task-form").addEventListener("submit",e=>{
 if(e.submitter?.value==="cancel")return;e.preventDefault();
 const title=$("#task-title").value.trim();if(!title)return;
 const data={title,due:$("#task-due").value||todayISO(),points:Math.max(0,Math.min(100,Number($("#task-points").value)||0)),repeat:$("#task-repeat").value,note:$("#task-note").value.trim()};
 if(editingTaskId!==null){
   const t=tasks.find(x=>x.id===editingTaskId);if(t){Object.assign(t,data);nativeNotify(t)}
   toast("Task updated");
 }else{
   const task={id:Date.now(),...data,done:false};tasks.push(task);nativeNotify(task);toast("New task added 🐾");
 }
 save();render();$("#task-dialog").close();$("#task-form").reset();editingTaskId=null;
});
$("#task-dialog").addEventListener("close",()=>{editingTaskId=null;$("#save-task").textContent="Add task"});
$("#save-settings").onclick=()=>{
 settings.name=$("#display-name").value.trim()||"Pup";
 settings.clicker=$("#clicker-toggle").checked;
 settings.notifications=$("#notification-toggle").checked;
 localStorage.setItem("pup_settings",JSON.stringify(settings));
 if(window.AndroidBridge)window.AndroidBridge.requestNotifications();
 tasks.forEach(nativeNotify);render();toast("Settings saved")
};
$("#display-name").value=settings.name;$("#clicker-toggle").checked=settings.clicker;
$("#notification-toggle").checked=settings.notifications!==false;
$("#export-data").onclick=()=>{
 const backup={format:"pup-tracker-backup-v1",exportedAt:new Date().toISOString(),tasks,settings,earned};
 const blob=new Blob([JSON.stringify(backup,null,2)],{type:"application/json"});
 const url=URL.createObjectURL(blob),a=document.createElement("a");a.href=url;a.download="pup-tracker-backup.json";a.click();URL.revokeObjectURL(url);toast("Backup exported")
};
$("#import-file").onchange=async e=>{
 const file=e.target.files?.[0];if(!file)return;
 try{
   const data=JSON.parse(await file.text());
   if(data.format!=="pup-tracker-backup-v1"||!Array.isArray(data.tasks))throw new Error("Invalid backup");
   if(!confirm("Import this backup? It will replace the tasks and points on this device."))return;
   tasks=data.tasks;settings=data.settings||settings;earned=Number(data.earned)||0;
   localStorage.setItem("pup_settings",JSON.stringify(settings));$("#display-name").value=settings.name||"Pup";$("#clicker-toggle").checked=!!settings.clicker;$("#notification-toggle").checked=settings.notifications!==false;
   save();render();tasks.forEach(nativeNotify);toast("Backup imported 🐾");
 }catch(err){alert("Couldn't import that backup. Please choose a Pup Tracker JSON backup.")}
 e.target.value="";
};
$("#reset-demo").onclick=()=>{if(confirm("Reset all demo tasks and points on this device?")){tasks=defaultTasks.map(t=>({...t,done:false}));earned=0;save();render();toast("Demo reset")}};
render();
if(window.AndroidBridge){window.AndroidBridge.requestNotifications();tasks.forEach(nativeNotify)}
if("serviceWorker" in navigator)window.addEventListener("load",()=>navigator.serviceWorker.register("./sw.js").catch(()=>{}));