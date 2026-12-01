import React from 'react'
import ReactDOM from 'react-dom/client'
import App from './App'
// 웹폰트 자체 탑재 — 설치 폰트에 기대면 PC마다 글자 폭이 달라 고정 폭 패널이 넘친다.
// split 판은 unicode-range 로 쪼개져 화면에 쓰인 글자 묶음만 내려받는다. 패밀리명은 `* Variable` 이다(tokens.css).
import 'wanted-sans/fonts/webfonts/variable/split/WantedSansVariable.css'
import 'pretendard/dist/web/variable/pretendardvariable-dynamic-subset.css'
import './index.css'

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <App />
  </React.StrictMode>,
)
