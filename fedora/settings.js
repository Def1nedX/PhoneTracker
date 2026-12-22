const modes = { center:'По центру', forehand:'Форхенд', backhand:'Бэкхенд', alternate:'Чередование', random:'Вразброс', fast:'Быстрые', topspin:'Верхнее вращение', backspin:'Нижнее вращение', custom:'Своя подача', infinite:'Без лимита' };
const groups = {
  'Серия': [
    ['mode','Подачи','center',modes], ['difficulty','Уровень',1,{1:'Лёгкий',2:'Средний',3:'Сложный'}],
    ['left','Левша',false], ['count','Мячей',10,1,500,1], ['interval','Пауза, с',1.25,.3,8,.05],
  ],
  'Робот · своя подача': [
    ['manual','Задать углы вместо цели',false],
    ['speed','Скорость, м/с',5,1,18,.1], ['angle','Подъём, °',8,-30,45,.5], ['direction','Направление, °',0,-40,40,.5],
    ['spread','Разброс, м',0,0,.75,.01], ['spin','Вращение X, рад/с',0,-600,600,1], ['sideSpin','Вращение Y, рад/с',0,-600,600,1],
    ['targetX','Цель X, м',0,-.74,.74,.01], ['targetZ','Цель Z, м',.85,.1,1.35,.01],
  ],
  'Ракетка и калибровка': [
    ['height','Высота, м',1.04,.8,1.5,.01], ['distance','От центра стола Z, м',1.54,1.2,2,.01], ['centerX','Центр X, м',0,-.6,.6,.01],
    ['face','Рабочая сторона','back',{back:'Задняя (−Z)',screen:'Экран (+Z)'}], ['handleLength','Длина рукоятки, м',.11,.04,.25,.005],
    ['gain','Масштаб движения',1,.5,2,.05], ['offsetX','От точки трекинга до лопасти · поправка X, м',0,-.3,.3,.005], ['offsetY','Поправка Y, м',0,-.3,.3,.005], ['offsetZ','Поправка Z, м',0,-.3,.3,.005],
    ['pitch','Наклон X, °',0,-90,90,1], ['yaw','Поворот Y, °',0,-180,180,1], ['roll','Крен Z, °',0,-180,180,1], ['delay','Буфер, мс',45,10,100,1],
  ],
  'Камера сцены': [
    ['view','Ракурс','player',{player:'Игрок',high:'Сверху',side:'Сбоку',free:'Свободный'}],
    ['fov','Вертикальный FOV, °',50,25,110,1], ['cameraHeight','Высота, м',1.79,.8,5,.01], ['cameraDistance','Дистанция, м',2.62,1.6,7,.01],
  ],
  'Вид и звук': [
    ['normal','Нормаль рабочей стороны',true], ['contact','Точка контакта',true], ['velocities','Скорости и векторы',true], ['axes','Оси лопасти',false], ['collider','Коллайдер лопасти',false],
    ['trail','След мяча',true], ['swing','След ракетки',false], ['prediction','Прогноз полёта',false], ['volume','Громкость, %',45,0,100,1],
  ],
};
const key = 'phoneTracker.training.v2';
export function settings(form) {
  const fields = [];
  let stored;
  try { stored = JSON.parse(localStorage.getItem(key)); } catch { /* optional */ }
  form.onsubmit = e => e.preventDefault();
  for (const [name, entries] of Object.entries(groups)) {
    const section = document.createElement('details');
    section.open = !fields.length;
    const summary = document.createElement('summary');
    summary.textContent = name;
    section.append(summary);
    for (const [id, text, initial, range, max, step] of entries) {
      const select = typeof range === 'object';
      const label = document.createElement('label');
      label.textContent = text;
      const field = document.createElement(select ? 'select' : 'input');
      field.id = id;
      if (select) for (const [value, title] of Object.entries(range)) field.add(new Option(title, value));
      else if (typeof initial === 'boolean') field.type = 'checkbox';
      else Object.assign(field, { type: 'number', min: range, max, step, required: true });
      function set(v) {
        if (field.type === 'checkbox') field.checked = v;
        else field.value = v;
      }
      const get = () => typeof initial === 'boolean' ? field.checked : typeof initial === 'number' ? Number(field.value) : field.value;
      set(typeof stored?.[id] === typeof initial ? stored[id] : initial);
      if (!field.checkValidity() || (select && !field.value)) set(initial);
      fields.push({ id, field, get, reset: () => set(initial) });
      label.append(field);
      section.append(label);
    }
    form.append(section);
  }
  const read = () => Object.fromEntries(fields.map(({ id, get }) => [id, get()]));
  let locked = false, preview = read();
  form.oninput = () => { if (form.checkValidity()) preview = read(); };
  function save() {
    const mode = form.querySelector('#mode').value;
    const manual = form.querySelector('#manual').checked;
    form.children[1].hidden = locked || mode !== 'custom';
    for (const field of form.children[1].querySelectorAll('input')) {
      const angle = ['angle','direction'].includes(field.id);
      const target = ['targetX','targetZ','spread'].includes(field.id);
      field.disabled = mode !== 'custom' || (angle && !manual) || (target && manual);
      field.parentElement.hidden = field.disabled;
    }
    form.querySelector('#count').disabled = mode === 'infinite';
    if (form.checkValidity()) {
      preview = read();
      try { localStorage.setItem(key, JSON.stringify(preview)); } catch { /* private mode */ }
    }
  }
  form.onchange = save;
  save();
  return {
    preview: () => preview,
    read() {
      form.querySelector(':invalid')?.closest('details')?.setAttribute('open','');
      if (!form.reportValidity()) return null;
      save();
      return read();
    },
    reset() { fields.forEach(f => f.reset()); save(); },
    lock(value) { locked = value; form.firstElementChild.hidden = locked; save(); },
  };
}
