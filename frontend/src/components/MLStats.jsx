import React, { useEffect, useState } from 'react'
import { Brain, Zap, TrendingDown, Loader } from 'lucide-react'
import axios from 'axios'
import { fetchModelInfo, fetchPredictions } from '../utils/mlService'

const MLStats = ({ nodes }) => {
  const [loading, setLoading] = useState(false)
  const [generatingTraffic, setGeneratingTraffic] = useState(false)
  const [predictions, setPredictions] = useState([])
  const [trafficGenerated, setTrafficGenerated] = useState(false)
  const [model, setModel] = useState(null)

  useEffect(() => {
    fetchModelInfo().then(setModel).catch(() => setModel(null))
  }, [])

  const generateDemoTraffic = async () => {
    setGeneratingTraffic(true)
    try {
      const leader = nodes.find(n => n.state === 'LEADER' && n.active) || nodes[0]
      const baseUrl = `http://localhost:${leader.port}`

      // Create the cold key first so it also has the oldest first-access time
      await axios.post(`${baseUrl}/cache/temp-upload`, {
        value: 'temporary-file-data',
        clientId: 'demo',
        sequenceNumber: Date.now()
      })

      await new Promise(r => setTimeout(r, 500))

      const hotKeys = [
        { key: 'user-session', value: 'active-user-12345' },
        { key: 'api-token', value: 'tok_secret_abc' },
        { key: 'config', value: 'production-settings' }
      ]

      for (const { key, value } of hotKeys) {
        await axios.post(`${baseUrl}/cache/${key}`, {
          value,
          clientId: 'demo',
          sequenceNumber: Date.now()
        })
      }

      for (let i = 0; i < 20; i++) {
        for (const { key } of hotKeys) {
          await axios.get(`${baseUrl}/cache/${key}`)
        }
      }

      setTrafficGenerated(true)
    } catch (e) {
      console.error('Failed to generate demo traffic', e)
    } finally {
      setGeneratingTraffic(false)
    }
  }

  const analyze = async () => {
    setLoading(true)
    try {
      const leader = nodes.find(n => n.state === 'LEADER' && n.active) || nodes[0]
      const statsRes = await axios.get(`http://localhost:${leader.port}/cache/access-stats`)
      const stats = statsRes.data.stats

      if (!stats || stats.length === 0) {
        setPredictions([])
        console.warn('No access stats available for prediction')
        return
      }

      setPredictions(await fetchPredictions(stats))
    } catch (e) {
      console.error('ML prediction failed', e)
    } finally {
      setLoading(false)
    }
  }

  const getProbabilityColor = (prob) => {
    if (prob < 0.4) return 'var(--error)'
    if (prob < 0.7) return 'var(--warning)'
    return 'var(--accent-green)'
  }

  const evictionCandidate = predictions[0]

  return (
    <div>
      {/* Model card */}
      <div style={{
        background: 'rgba(138, 43, 226, 0.08)',
        borderRadius: '8px',
        padding: '0.75rem 1rem',
        marginBottom: '1rem',
        border: '1px solid rgba(138, 43, 226, 0.3)',
        fontSize: '0.8rem',
        color: 'var(--text-secondary)'
      }}>
        {model ? (
          <>
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem', marginBottom: '0.35rem' }}>
              <Brain size={14} color="var(--accent-purple)" />
              <strong style={{ color: 'var(--accent-purple)' }}>
                {model.model_type} · {model.n_estimators} trees
              </strong>
            </div>
            <div>Trained on a {model.workload}</div>
            <div style={{ display: 'flex', gap: '1rem', marginTop: '0.35rem', fontFamily: 'monospace' }}>
              <span>accuracy {(model.accuracy * 100).toFixed(1)}%</span>
              <span>AUC {model.roc_auc}</span>
              <span style={{ opacity: 0.7 }}>vs LRU {model.lru_baseline_auc}</span>
            </div>
          </>
        ) : (
          <span>ML service offline - the cache falls back to LRU eviction.</span>
        )}
      </div>

      <div style={{ marginBottom: '1rem' }}>
        <button
          className="btn"
          onClick={generateDemoTraffic}
          disabled={generatingTraffic}
          style={{
            width: '100%',
            justifyContent: 'center',
            background: trafficGenerated ? 'rgba(0, 255, 157, 0.2)' : 'rgba(0, 240, 255, 0.2)',
            border: `1px solid ${trafficGenerated ? 'var(--accent-green)' : 'var(--accent-blue)'}`,
            marginBottom: '0.5rem'
          }}
        >
          {generatingTraffic ? (
            <><Loader size={16} className="spinning" /> Generating Traffic...</>
          ) : trafficGenerated ? (
            <><Zap size={16} /> Traffic Generated - Ready to Analyze</>
          ) : (
            <><Zap size={16} /> Generate Demo Traffic</>
          )}
        </button>
        <p style={{ fontSize: '0.75rem', color: 'var(--text-secondary)', textAlign: 'center', margin: 0 }}>
          Creates hot keys (frequently accessed) and cold keys (rarely accessed)
        </p>
      </div>

      <div style={{ marginBottom: '1rem' }}>
        <button
          className="btn"
          onClick={analyze}
          disabled={loading}
          style={{
            width: '100%',
            justifyContent: 'center',
            background: 'var(--accent-purple)',
            border: 'none'
          }}
        >
          <Brain size={16} /> {loading ? 'Analyzing...' : 'Analyze Eviction Candidates'}
        </button>
      </div>

      {predictions.length > 0 ? (
        <div>
          {evictionCandidate && (
            <div style={{
              background: 'rgba(255, 77, 77, 0.1)',
              borderRadius: '8px',
              padding: '1rem',
              border: '1px solid var(--error)',
              marginBottom: '1rem'
            }}>
              <div style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                marginBottom: '0.5rem'
              }}>
                <span style={{ color: 'var(--text-secondary)', fontSize: '0.85rem' }}>
                  <TrendingDown size={14} style={{ marginRight: '0.25rem', verticalAlign: 'middle' }} />
                  Evicted first
                </span>
                <span style={{ color: 'var(--error)', fontWeight: 'bold', fontSize: '0.9rem' }}>
                  {Math.round(evictionCandidate.probability * 100)}% likely to be reused
                </span>
              </div>
              <div style={{ fontWeight: 'bold', color: 'var(--error)', fontSize: '1.3rem' }}>
                {evictionCandidate.key}
              </div>
            </div>
          )}

          <div style={{
            background: 'rgba(255, 255, 255, 0.03)',
            borderRadius: '8px',
            padding: '1rem',
            border: '1px solid var(--border-color)'
          }}>
            <div style={{
              fontSize: '0.85rem',
              color: 'var(--text-secondary)',
              marginBottom: '0.75rem',
              display: 'flex',
              alignItems: 'center',
              gap: '0.5rem'
            }}>
              <Brain size={14} />
              All Keys - Probability of Being Reused
            </div>

            <div style={{ display: 'flex', flexDirection: 'column', gap: '0.75rem' }}>
              {predictions.map((pred, idx) => {
                const probPercent = Math.round(pred.probability * 100)
                const color = getProbabilityColor(pred.probability)
                const badge = idx === 0 ? 'EVICT FIRST'
                  : pred.probability >= 0.7 ? 'HOT'
                  : pred.probability >= 0.4 ? 'WARM' : 'COLD'

                return (
                  <div key={pred.key}>
                    <div style={{
                      display: 'flex',
                      justifyContent: 'space-between',
                      alignItems: 'center',
                      marginBottom: '0.25rem'
                    }}>
                      <span style={{
                        fontWeight: idx === 0 ? 'bold' : 'normal',
                        color: idx === 0 ? 'var(--error)' : 'var(--text-primary)',
                        fontSize: '0.9rem',
                        display: 'flex',
                        alignItems: 'center',
                        gap: '0.5rem'
                      }}>
                        {pred.key}
                        <span style={{
                          fontSize: '0.65rem',
                          background: idx === 0 ? 'var(--error)' : color,
                          color: '#000',
                          padding: '0.1rem 0.4rem',
                          borderRadius: '4px',
                          fontWeight: 'bold'
                        }}>
                          {badge}
                        </span>
                      </span>
                      <span style={{
                        color,
                        fontWeight: 'bold',
                        fontSize: '0.85rem',
                        fontFamily: 'monospace'
                      }}>
                        {probPercent}%
                      </span>
                    </div>

                    <div style={{
                      height: '8px',
                      background: 'var(--border-color)',
                      borderRadius: '4px',
                      overflow: 'hidden'
                    }}>
                      <div style={{
                        height: '100%',
                        width: `${probPercent}%`,
                        background: color,
                        borderRadius: '4px',
                        transition: 'width 0.3s ease'
                      }} />
                    </div>

                    {pred.debug && (
                      <div style={{
                        fontSize: '0.7rem',
                        color: 'var(--text-secondary)',
                        marginTop: '0.25rem',
                        display: 'flex',
                        gap: '0.75rem'
                      }}>
                        <span>Accesses: {pred.debug.accessCount}</span>
                        <span>Idle: {pred.debug.secSinceAccess}s</span>
                        <span>Avg gap: {pred.debug.avgIntervalSec}s</span>
                      </div>
                    )}
                  </div>
                )
              })}
            </div>
          </div>

          <div style={{
            marginTop: '0.75rem',
            fontSize: '0.75rem',
            color: 'var(--text-secondary)',
            display: 'flex',
            justifyContent: 'center',
            gap: '1rem'
          }}>
            <span><span style={{ color: 'var(--error)' }}>●</span> Cold (Evict)</span>
            <span><span style={{ color: 'var(--warning)' }}>●</span> Warm</span>
            <span><span style={{ color: 'var(--accent-green)' }}>●</span> Hot (Keep)</span>
          </div>
        </div>
      ) : (
        <div style={{ textAlign: 'center', color: 'var(--text-secondary)', padding: '1.5rem 0', fontSize: '0.9rem' }}>
          <p style={{ marginBottom: '0.5rem' }}>
            {trafficGenerated
              ? 'Traffic generated! Click "Analyze" to see ML predictions.'
              : 'Generate demo traffic first, then analyze.'}
          </p>
          <span style={{ fontSize: '0.8rem', opacity: 0.7 }}>
            The model ranks keys by how likely they are to be requested again.
          </span>
        </div>
      )}
    </div>
  )
}

export default MLStats
