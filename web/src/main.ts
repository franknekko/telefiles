import { mount } from 'svelte'
import './app.css'
import App from './App.svelte'
import { registerStreaming } from './stream'

registerStreaming()

const app = mount(App, {
  target: document.getElementById('app')!,
})

export default app
